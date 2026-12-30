package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"io"
	"math/rand/v2"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
)

const apiPath = "/device/teamops"

var (
	uuid        = regexp.MustCompile(`^[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}$`)
	errServer   = errors.New("请指定 HTTPS 服务器地址，不含路径、账号或参数")
	errCA       = errors.New("请检查 CA 证书文件，需使用 PEM 格式")
	errRevoked  = errors.New("设备凭据已失效，请在网页核对设备后重新配对")
	errRetry    = errors.New("无法连接服务，请检查地址、网络和 HTTPS 证书")
	errProtocol = errors.New("服务器响应无效，请核对服务地址与代理版本")
	errRefused  = errors.New("服务器拒绝了请求，请核对配对码、权限或服务配置")
	errReceipt  = errors.New("回执未被接受，请在网页核对任务状态")
)

type job struct {
	ID    string          `json:"id"`
	Lease string          `json:"lease"`
	Kind  string          `json:"kind"`
	Input json.RawMessage `json:"input"`
}

type permissions struct {
	Meetings bool
	Send     bool
	Browser  bool
}

type claim struct {
	UpdateCheck string       `json:"updateCheck"`
	Grants      *permissions `json:"grants"`
	State       string       `json:"state"`
	Job         *job         `json:"job"`
}

type receipt struct {
	ID      string          `json:"id"`
	Lease   string          `json:"lease"`
	Outcome string          `json:"outcome"`
	Result  json.RawMessage `json:"result"`
}

type API struct {
	client       *http.Client
	base         string
	auth         string
	minutes      bool
	updateChecks bool
}

func newAPI(d *device, allowLoopback bool) (*API, error) {
	u, err := url.Parse(d.Server)
	if err != nil || u.Hostname() == "" || u.User != nil || (u.EscapedPath() != "" && u.EscapedPath() != "/") ||
		strings.ContainsAny(d.Server, "?#") {
		return nil, errServer
	}
	if u.Scheme != "https" && !(allowLoopback && u.Scheme == "http" && net.ParseIP(u.Hostname()).IsLoopback()) {
		return nil, errServer
	}
	cfg := &tls.Config{MinVersion: tls.VersionTLS12}
	if len(d.CA) > 0 {
		// The public trust bundle is copied into device state during pairing.
		// Reject an accidentally supplied server certificate + private key.
		if bytes.Contains(d.CA, []byte("PRIVATE KEY-----")) {
			return nil, errCA
		}
		cfg.RootCAs, err = x509.SystemCertPool()
		if err != nil || !cfg.RootCAs.AppendCertsFromPEM(d.CA) {
			return nil, errCA
		}
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.TLSClientConfig = cfg
	// Both endpoints share an origin. WebSocket Upgrade requires HTTP/1.1.
	transport.Protocols = new(http.Protocols)
	transport.Protocols.SetHTTP1(true)
	client := &http.Client{
		Transport: transport, Timeout: 15 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	return &API{client: client, base: strings.TrimSuffix(u.String(), "/") + apiPath, auth: d.authorization()}, nil
}

func (a *API) post(ctx context.Context, path string, payload, response any) error {
	body, err := json.Marshal(payload)
	if err != nil || len(body) > 512<<10 {
		return errProtocol
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, a.base+path, bytes.NewReader(body))
	if err != nil {
		return errServer
	}
	req.Header.Set("Content-Type", "application/json")
	if path == "/update" {
		// Old servers omit the consent attestation and cannot authorize installation.
		mode := "1"
		if _, ok := payload.(commitQuery); ok {
			mode = "commit"
		}
		req.Header.Set("X-Databuddy-Update-Consent", mode)
	}
	if path == "/claim" && a.updateChecks {
		req.Header.Set("X-Databuddy-Update-Check", "1")
	}
	if path == "/claim" && a.minutes {
		req.Header.Set("X-Databuddy-Minutes", "1")
	}
	if path == "/series" {
		req.Header.Set("X-Databuddy-Series", "2")
	}
	if path != "/pair" {
		req.Header.Set("Authorization", a.auth)
	}
	resp, err := a.client.Do(req)
	if err != nil {
		return errRetry
	}
	defer resp.Body.Close()
	switch status := resp.StatusCode; {
	case status == 401 || status == 403:
		if path == "/pair" {
			return errRefused
		}
		return errRevoked
	case status == 408 || status == 429 || status >= 500:
		return errRetry
	case path == "/receipt" && (status == 400 || status == 409 || status == 410):
		return errReceipt
	case status != 200 && status != 201:
		return errRefused
	}
	const max = 32 << 10
	data, err := io.ReadAll(io.LimitReader(resp.Body, max+1))
	if err != nil {
		return errRetry
	}
	if len(data) > max || json.Unmarshal(data, response) != nil {
		return errProtocol
	}
	return nil
}

// Randomize polling and reconnects to avoid synchronized retries after outages.
type backoff struct{ delay time.Duration }

func (b *backoff) next() time.Duration {
	b.delay = min(time.Minute, max(2*time.Second, b.delay*2))
	return b.delay/2 + rand.N(b.delay/2)
}

func wait(ctx context.Context, d time.Duration, wake <-chan struct{}) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
	case <-wake:
		return true
	case <-timer.C:
	}
	return false
}

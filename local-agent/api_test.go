package main

import (
	"databuddy/local-agent/internal/desktoptest"

	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/coder/websocket"
)

const (
	deviceID = "ad1f229f-735f-4e3d-b48c-1f80fc66ed87"
	jobID    = "84eab10e-9ed1-4366-b4cb-fbebe278cafe"
	lease    = "75de97fb-4258-4b5e-9a0f-75b85591eac8"
	testCode = "ABCDEF234567ABCDEFGH"
)

func caPEM(s *httptest.Server) []byte {
	return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: s.Certificate().Raw})
}

func TestOriginAndTLS(t *testing.T) {
	for _, url := range []string{
		"http://example.test", "http://localhost", "http://127.0.0.1.example.test",
		"https://user:pass@example.test", "https://example.test/path", "https://example.test?key=value", "https://example.test#x",
		"", "//example.test", "ws://127.0.0.1", "http://10.0.0.1",
	} {
		if _, err := newAPI(&device{Server: url}, true); err != errServer {
			t.Error("unexpected URL accepted", url)
		}
	}
	for _, url := range []string{"http://127.0.0.1:8080", "http://[::1]"} {
		if _, err := newAPI(&device{Server: url}, false); err != errServer {
			t.Error("missing loopback opt-in")
		}
		if _, err := newAPI(&device{Server: url}, true); err != nil {
			t.Error(err)
		}
	}
	s := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/other" {
			t.Error("redirect followed")
		}
		http.Redirect(w, r, "/other", http.StatusTemporaryRedirect)
	}))
	defer s.Close()
	d := &device{Server: s.URL}
	api, err := newAPI(d, false)
	if err != nil {
		t.Fatal(err)
	}
	if err = api.post(t.Context(), "/pair", nil, nil); err != errRetry {
		t.Fatal("trusted unrecognized TLS root")
	}
	d.CA = []byte("malformed")
	if _, err = newAPI(d, false); err != errCA {
		t.Fatal("invalid CA accepted")
	}
	d.CA = append(caPEM(s), []byte("-----BEGIN PRIVATE KEY-----")...)
	if _, err = newAPI(d, false); err != errCA {
		t.Fatal("private key in CA bundle accepted")
	}
	d.CA = caPEM(s)
	api, err = newAPI(d, false)
	if err != nil {
		t.Fatal(err)
	}
	if err = api.post(t.Context(), "/pair", nil, nil); err != errRefused {
		t.Fatal("unexpected redirect response", err)
	}
	ws, resp, err := websocket.Dial(t.Context(), api.base+"/wake", &websocket.DialOptions{HTTPClient: api.client})
	if ws != nil || err == nil || resp == nil || resp.StatusCode != 307 {
		t.Fatal("WSS redirect must stop at original origin")
	}
}

func inputPairingCode(t *testing.T) {
	t.Helper()
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	old := os.Stdin
	os.Stdin = r
	t.Cleanup(func() { os.Stdin = old; r.Close() })
	fmt.Fprintln(w, testCode)
	w.Close()
}

func TestPairStatusForget(t *testing.T) {
	state := store{dir: filepath.Join(t.TempDir(), "private")}
	config, err := prepareExports(state)
	if err != nil {
		t.Fatal(err)
	}
	s := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != apiPath+"/pair" || r.Method != "POST" || r.Header.Get("Authorization") != "" || r.URL.RawQuery != "" {
			t.Error("pair URL or auth")
		}
		var req struct {
			Code, Secret, Name, MeetingSource string
			Capabilities, Targets             []string
		}
		dec := json.NewDecoder(r.Body)
		dec.DisallowUnknownFields()
		if dec.Decode(&req) != nil || req.Code != testCode || req.Name != "设备" || req.MeetingSource != "EXPORT" ||
			!slices.Equal(req.Capabilities, []string{"LIST", "IMPORT"}) || len(req.Targets) != 0 {
			t.Error("unexpected pair request")
		}
		if b, err := base64.RawURLEncoding.Strict().DecodeString(req.Secret); err != nil || len(b) != 32 {
			t.Error("invalid secret")
		}
		digest := sha256.Sum256([]byte(req.Secret))
		fmt.Fprintf(w, `{"deviceId":%q,"fingerprint":"%X","actor":"alice","tenantName":"Example"}`, deviceID, digest[:6])
	}))
	defer s.Close()
	ca := filepath.Join(t.TempDir(), "ca.pem")
	if err := os.WriteFile(ca, caPEM(s), 0600); err != nil {
		t.Fatal(err)
	}
	inputPairingCode(t)
	args := []string{"pair", "--state-dir", state.dir, "--server", s.URL, "--ca", ca, "--config", config, "--name", "设备"}
	if err := command(t.Context(), append(args, "--code", testCode)); err == nil || strings.Contains(err.Error(), testCode) {
		t.Fatal("code accepted or leaked in argv")
	}
	if err := command(t.Context(), args); err != nil {
		t.Fatal(err)
	}
	if err := command(t.Context(), args); err == nil {
		t.Fatal("pairing replaced existing state")
	}
	d, err := state.load()
	if err != nil || d.ID != deviceID || d.Actor != "alice" || d.TenantName != "Example" || d.Approved || !private(state.path(), false) {
		t.Fatal("bad device", err)
	}
	b, err := os.ReadFile(state.path())
	if err != nil || bytes.Contains(b, []byte(testCode)) || (runtime.GOOS == "windows" && bytes.Contains(b, []byte(d.Secret))) {
		t.Fatal("bad storage")
	}
	lock, err := state.lock()
	if err != nil {
		t.Fatal(err)
	}
	if err := command(t.Context(), []string{"status", "--state-dir", state.dir}); err != nil {
		t.Fatal(err)
	}
	forget := []string{"forget", "--state-dir", state.dir}
	if err := command(t.Context(), forget); err != errLocked {
		t.Fatal("forget while active")
	}
	lock.Close()
	if runtime.GOOS != "windows" {
		if err := os.Chmod(state.path(), 0644); err != nil {
			t.Fatal(err)
		}
		if _, err := state.load(); err != errState {
			t.Fatal("read insecure credential file")
		}
	}
	if err := command(t.Context(), forget); err != nil {
		t.Fatal(err)
	}
	if _, err := state.load(); err != errNotPaired {
		t.Fatal("credential still available")
	}
}

// Exercise the actual subprocess boundary. Only a local IDENTITY probe with
// a fresh job ID and no account, grant or code can return a successful result.
func TestMain(m *testing.M) {
	if len(os.Args) == 2 && (os.Args[1] == "probe-v1" || os.Args[1] == "probe-minutes") {
		var body map[string]string
		if json.NewDecoder(os.Stdin).Decode(&body) != nil || body["protocol"] != "welink-cli/v1" || !uuid.MatchString(body["jobId"]) {
			os.Exit(1)
		}
		switch {
		case os.Args[1] == "probe-minutes" && body["operation"] == "IDENTITY" && len(body) == 3:
			fmt.Print(`{"protocol":"welink-cli/v1","account":"local:alice","operations":["LIST","IMPORT","MINUTES"]}`)
		case os.Args[1] == "probe-minutes" && body["operation"] == "MINUTES" &&
			body["expectedAccount"] == "local:alice" && body["keyword"] == "研发计划" && len(body) == 5:
			fmt.Print(`{"account":"local:alice","text":"已发布纪要"}`)
		case body["operation"] == "IDENTITY" && len(body) == 3:
			fmt.Print(`{"protocol":"welink-cli/v1","account":"local:alice","operations":["LIST","IMPORT"]}`)
		case body["operation"] == "LIST" && body["expectedAccount"] == "local:alice" && len(body) == 5:
			fmt.Print(`{"account":"local:alice","meetings":[]}`)
		default:
			os.Exit(1)
		}
		os.Exit(0)
	}
	if len(os.Args) == 2 && os.Args[1] == "probe-list" {
		var body map[string]string
		if json.NewDecoder(os.Stdin).Decode(&body) != nil || len(body) != 4 ||
			body["operation"] != "LIST" || body["expectedAccount"] != "local:alice" || !uuid.MatchString(body["jobId"]) {
			os.Exit(1)
		}
		fmt.Fprintln(os.Stderr, "private adapter diagnostics")
		switch body["date"] {
		case "2026-01-03":
			fmt.Print(`{"account":"local:alice","meetings":[{"id":"hidden","title":"private","heldAt":"2026-01-03T04:00:00Z"}]}`)
		case "2026-01-07":
			fmt.Print(`{"account":"local:alice","meetings":[
				{"id":"hidden","title":"private","heldAt":"2026-01-07T04:00:00Z","seriesId":"secret","endedAt":"2026-01-07T05:00:00Z","transcriptReady":true},
				{"id":"weekly-m1","title":"周会","heldAt":"2026-01-07T03:00:00Z","seriesId":"weekly","endedAt":"2026-01-07T04:00:00Z","transcriptReady":true}]}`)
		case "2026-01-04":
			fmt.Print(`{"account":"local:alice","meetings":[]}`)
		case "2026-01-05":
			fmt.Print(`{"account":"local:bob","meetings":[]}`)
		default:
			fmt.Print(`{"account":"local:alice","meetings":[],"token":"private"}`)
		}
		os.Exit(0)
	}
	if len(os.Args) == 2 && os.Args[1] == "probe-import" {
		var body map[string]any
		if json.NewDecoder(os.Stdin).Decode(&body) != nil || len(body) != 5 || body["requestAttestation"] != true ||
			body["operation"] != "IMPORT" || body["expectedAccount"] != "local:alice" || body["meetingId"] != "weekly-m1" || body["jobId"] != jobID {
			os.Exit(1)
		}
		fmt.Print(`{"account":"local:alice","text":"已获授权的转写"}`)
		os.Exit(0)
	}
	if len(os.Args) == 2 && os.Args[1] == "probe-pairing" {
		var body map[string]string
		if json.NewDecoder(os.Stdin).Decode(&body) != nil || len(body) != 2 ||
			body["operation"] != "IDENTITY" || !uuid.MatchString(body["jobId"]) {
			os.Exit(1)
		}
		fmt.Print(`{"account":"local:alice"}`)
		os.Exit(0)
	}
	os.Exit(desktoptest.Run(m))
}

func TestPairChecksLocalIdentityBeforeAnyRegistration(t *testing.T) {
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	state := store{dir: filepath.Join(t.TempDir(), "device")}
	config := filepath.Join(t.TempDir(), "private.json")
	var requests atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		var body struct {
			Code, Secret, Name, MeetingSource string
			Capabilities, Targets             []string
		}
		dec := json.NewDecoder(r.Body)
		dec.DisallowUnknownFields()
		if r.URL.Path != apiPath+"/pair" || dec.Decode(&body) != nil || body.MeetingSource != "CLI" ||
			body.Name != "Office" || body.Code != testCode || len(body.Targets) != 0 ||
			!slices.Equal(body.Capabilities, []string{"LIST", "IMPORT"}) {
			t.Error("unexpected fields or source at registration")
		}
		sum := sha256.Sum256([]byte(body.Secret))
		fmt.Fprintf(w, `{"deviceId":%q,"fingerprint":"%X","actor":"alice","tenantName":"Example"}`, deviceID, sum[:6])
	}))
	defer server.Close()
	ca := filepath.Join(t.TempDir(), "ca.pem")
	if err := os.WriteFile(ca, caPEM(server), 0600); err != nil {
		t.Fatal(err)
	}
	pair := func(account string) error {
		raw, err := json.Marshal(map[string]any{
			"executable": exe, "expectedAccount": account,
			"commands": map[string][]string{
				"IDENTITY": {"probe-pairing"}, "LIST": {"unused"}, "IMPORT": {"unused"},
			},
		})
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(config, raw, 0600); err != nil {
			t.Fatal(err)
		}
		inputPairingCode(t)
		return state.pair(t.Context(), pairOptions{server: server.URL, config: config, ca: ca, name: "Office"})
	}
	if err := pair("local:bob"); err == nil || !strings.Contains(err.Error(), "登录身份") ||
		strings.Contains(err.Error(), "local:") || requests.Load() != 0 {
		t.Fatal("wrong CLI account was exposed or registered")
	}
	if _, err := state.load(); err != errNotPaired {
		t.Fatal("wrong account must not create a device")
	}
	if err := pair("local:alice"); err != nil || requests.Load() != 1 {
		t.Fatal("verified local CLI registration failed", err)
	}
}

func TestPairRejectsControlCharactersAndChangedPreview(t *testing.T) {
	for _, value := range []string{"", " ", "\n", "a\x1b[2J", "a\u202Eb", strings.Repeat("a", 257)} {
		if displayable(value) {
			t.Error("unsafe owner accepted")
		}
	}
	if !displayable("示例单位") {
		t.Error("valid owner rejected")
	}
	state := store{dir: filepath.Join(t.TempDir(), "private")}
	config, err := prepareExports(state)
	if err != nil {
		t.Fatal(err)
	}
	opts := pairOptions{server: "https://unit.test", name: "desktop", config: config, previewDigest: new([32]byte)}
	if err := state.pair(t.Context(), opts); err != errChanged {
		t.Fatal("accepted an unreviewed connector", err)
	}
}

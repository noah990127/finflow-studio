package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"databuddy/local-agent/internal/welink"
	"github.com/coder/websocket"
)

func fixture(t *testing.T) *worker {
	t.Helper()
	s := store{dir: filepath.Join(t.TempDir(), "private")}
	config, err := prepareExports(s)
	if err != nil {
		t.Fatal(err)
	}
	c, err := welink.Load(config)
	if err != nil {
		t.Fatal(err)
	}
	d := &device{
		ID: deviceID, Secret: base64.RawURLEncoding.EncodeToString(make([]byte, 32)),
		Server: "https://unit.test", ConfigPath: config, ConfigDigest: c.ConfigDigest(), Actor: "alice", TenantName: "Example",
	}
	api, err := newAPI(d, false)
	if err != nil {
		t.Fatal(err)
	}
	return &worker{s: s, d: d, api: api, log: io.Discard}
}

func TestWSSWakeClaimsOverHTTPS(t *testing.T) {
	w := fixture(t)
	ctx, stop := context.WithTimeout(t.Context(), 6*time.Second)
	defer stop()
	pending := make(chan struct{})
	var claims, receipts atomic.Int32
	s := httptest.NewTLSServer(http.HandlerFunc(func(rw http.ResponseWriter, req *http.Request) {
		if req.Header.Get("Authorization") != w.d.authorization() || req.URL.RawQuery != "" {
			t.Error("missing authentication or query leak")
		}
		switch req.URL.Path {
		case apiPath + "/wake":
			ws, err := websocket.Accept(rw, req, nil)
			if err != nil {
				t.Error(err)
				return
			}
			defer ws.CloseNow()
			select {
			case <-pending:
			case <-ctx.Done():
				return
			}
			ws.Write(ctx, websocket.MessageText, []byte("wake"))
			ws.Read(ctx)
		case apiPath + "/claim":
			switch claims.Add(1) {
			case 1:
				fmt.Fprint(rw, `{"state":"PENDING","job":null}`)
				close(pending)
			case 2:
				fmt.Fprintf(rw, `{"state":"ACTIVE","job":{"id":"%s","lease":"%s","kind":"LIST","input":{"date":"2026-12-14"}}}`, jobID, lease)
			default:
				rw.WriteHeader(403)
			}
		case apiPath + "/receipt":
			var r receipt
			if json.NewDecoder(req.Body).Decode(&r) != nil || r.Outcome != "SUCCESS" || r.ID != jobID || r.Lease != lease || string(r.Result) != `{"meetings":[]}` {
				t.Error("invalid list receipt")
			}
			receipts.Add(1)
			fmt.Fprint(rw, `{"accepted":true}`)
		default:
			t.Error("unexpected endpoint")
		}
	}))
	defer s.Close()
	w.d.Server = s.URL
	w.d.CA = caPEM(s)
	var err error
	w.api, err = newAPI(w.d, false)
	if err != nil {
		t.Fatal(err)
	}
	if err = w.run(ctx); err != errRevoked || claims.Load() != 3 || receipts.Load() != 1 {
		t.Fatal("did not wake or stop", err)
	}
}

type roundTrip func(*http.Request) (*http.Response, error)

func (f roundTrip) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }
func reply(code int, body string) (*http.Response, error) {
	return &http.Response{StatusCode: code, Body: io.NopCloser(strings.NewReader(body))}, nil
}

func TestPollingSurvivesOfflineSocket(t *testing.T) {
	w := fixture(t)
	synctest.Test(t, func(t *testing.T) {
		var claims int
		w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
			if r.URL.Path == apiPath+"/wake" {
				return reply(503, "")
			}
			claims++
			switch claims {
			case 1:
				return reply(502, "")
			case 2:
				return reply(200, `{"state":"ACTIVE"}`)
			default:
				return reply(401, "")
			}
		})
		started := time.Now()
		if err := w.run(t.Context()); err != errRevoked || claims != 3 || time.Since(started) < 14*time.Second {
			t.Error("fallback or retry timing", err)
		}
	})
}

type simulatedSend struct {
	calls int
	run   func() (json.RawMessage, error)
}

func (c *simulatedSend) CanReadMinutes(string) bool { return false }
func (c *simulatedSend) Capabilities() []string     { return []string{"SEND"} }
func (c *simulatedSend) Execute(context.Context, string, string, json.RawMessage) (json.RawMessage, error) {
	c.calls++
	return c.run()
}
func sendJob() *job {
	return &job{ID: jobID, Kind: "SEND", Lease: lease, Input: json.RawMessage(`{"target":"unit","text":"private-message"}`)}
}

func TestLostReceiptNeverRepeatsSend(t *testing.T) {
	w := fixture(t)
	var logs bytes.Buffer
	w.log = &logs
	c := &simulatedSend{run: func() (json.RawMessage, error) {
		d, err := w.s.load()
		if err != nil || d.Pending == nil || d.Pending.Outcome != "UNCERTAIN" {
			t.Fatal("missing durable intent")
		}
		return json.RawMessage(`{"receipt":"ok"}`), nil
	}}
	var previous string
	tries := 0
	w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
		data, _ := io.ReadAll(r.Body)
		tries++
		if r.URL.Path != apiPath+"/receipt" || !bytes.Contains(data, []byte(`"outcome":"SUCCESS"`)) || bytes.Contains(data, []byte("private-message")) {
			t.Error("receipt payload")
		}
		if tries == 1 {
			previous = string(data)
			return nil, errors.New("private-transport-details")
		}
		if string(data) != previous {
			t.Error("changed receipt")
		}
		return reply(200, `{"accepted":true}`)
	})
	synctest.Test(t, func(t *testing.T) {
		if err := w.process(t.Context(), c, sendJob(), nil); err != nil {
			t.Fatal(err)
		}
	})
	if err := w.process(t.Context(), c, sendJob(), nil); err != errProtocol {
		t.Fatal("duplicate send not rejected")
	}
	d, err := w.s.load()
	if err != nil || d.Pending != nil || c.calls != 1 || tries != 2 || strings.Contains(logs.String(), "private-") {
		t.Fatal("retry or privacy failure")
	}
}

func TestRestartReportsAmbiguousSendOnly(t *testing.T) {
	w := fixture(t)
	ctx, cancel := context.WithCancel(t.Context())
	c := &simulatedSend{run: func() (json.RawMessage, error) {
		cancel()
		return nil, &welink.Error{Ambiguous: true}
	}}
	if err := w.process(ctx, c, sendJob(), nil); !errors.Is(err, context.Canceled) {
		t.Fatal("unexpected process return", err)
	}
	b, _ := os.ReadFile(w.s.path())
	if bytes.Contains(b, []byte("private-message")) {
		t.Fatal("message persisted")
	}
	d, err := w.s.load()
	if err != nil || d.Pending == nil {
		t.Fatal("missing pending send")
	}
	w.d = d
	var attempts int
	w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
		switch r.URL.Path {
		case apiPath + "/wake":
			return reply(503, "")
		case apiPath + "/receipt":
			attempts++
			var res receipt
			if json.NewDecoder(r.Body).Decode(&res) != nil || res.Outcome != "UNCERTAIN" || string(res.Result) != "{}" {
				t.Error("unexpected receipt")
			}
			return reply(409, "")
		default:
			if attempts != 1 {
				t.Error("new claim before resolving pending send")
			}
			return reply(401, "")
		}
	})
	if err = w.run(t.Context()); err != errRevoked || attempts != 1 || c.calls != 1 || d.Pending != nil {
		t.Fatal("recovery failed", err)
	}
}

func TestChangedLocalGrantStopsBeforeAction(t *testing.T) {
	w := fixture(t)
	if err := os.WriteFile(w.d.ConfigPath, append(exportConfig(w.s), '\n'), 0600); err != nil {
		t.Fatal(err)
	}
	c := &simulatedSend{}
	if err := w.process(t.Context(), c, sendJob(), nil); err != errChanged || c.calls != 0 {
		t.Fatal("changed config allowed execution")
	}
}

func TestSendFailsClosedIfJournalUnavailable(t *testing.T) {
	w := fixture(t)
	if err := os.Mkdir(w.s.path()+".tmp", 0700); err != nil {
		t.Fatal(err)
	}
	c := &simulatedSend{}
	if err := w.process(t.Context(), c, sendJob(), nil); err != errState || c.calls != 0 {
		t.Fatal("send without durable intent", err)
	}
}

func TestOnlySuccessfulImportGetsLongReceiptTimeout(t *testing.T) {
	w := fixture(t)
	for _, tc := range []struct {
		kind, outcome string
		expected      time.Duration
	}{
		{"IMPORT", "SUCCESS", 350 * time.Second},
		{"IMPORT", "FAILED", 15 * time.Second},
		{"LIST", "SUCCESS", 15 * time.Second},
		{"SEND", "SUCCESS", 15 * time.Second},
	} {
		w.api.client.Transport = roundTrip(func(req *http.Request) (*http.Response, error) {
			deadline, ok := req.Context().Deadline()
			if remaining := time.Until(deadline); !ok || remaining > tc.expected || remaining < tc.expected-time.Second {
				t.Error("unexpected timeout", tc.kind, tc.outcome, remaining)
			}
			return reply(200, `{"accepted":true}`)
		})
		r := receipt{ID: jobID, Lease: lease, Outcome: tc.outcome, Result: json.RawMessage("{}")}
		if err := w.report(t.Context(), &r, tc.kind); err != nil {
			t.Fatal(err)
		}
	}
}

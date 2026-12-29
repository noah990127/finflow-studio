package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"testing"
	"testing/synctest"
	"time"
)

func TestNotificationDestination(t *testing.T) {
	for _, base := range []string{"http://host", "http://127.0.0.1", "file://host", "javascript:alert(1)",
		"https://user:pass@host", "https://host/path", "https://host?q=key", "https://host#other", "https://host\\another"} {
		if workbenchURL(base+apiPath) != "" {
			t.Error("invalid activation URL", base)
		}
	}
	for _, base := range []string{"https://studio.example", "https://[::1]:10443"} {
		if workbenchURL(base+apiPath) != base+"/#/" {
			t.Error("trusted activation rejected")
		}
	}
}

func TestNotificationScopeAndHandoff(t *testing.T) {
	w := fixture(t)
	var raw string
	w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
		data, _ := io.ReadAll(r.Body)
		if r.URL.Path != apiPath+"/notifications/poll" || string(data) != "{}" ||
			r.Header.Get("Authorization") != w.d.authorization() || r.URL.RawQuery != "" || r.Header.Get("Cookie") != "" {
			t.Error("incorrect notification request")
		}
		return reply(200, raw)
	})
	calls := 0
	feed := notificationFeed{store: w.s, api: w.api, device: deviceID, post: func(_ context.Context, target string, test bool) bool {
		if target != "https://unit.test/#/" || test {
			t.Error("untrusted destination")
		}
		calls++
		return calls > 1
	}}
	for _, raw = range []string{`{}`, `{"enabled":true}`, `{"enabled":false,"notice":{"kind":"TEAM"}}`} {
		if r, err := feed.poll(t.Context()); err != nil || r != nil {
			t.Error("missing grant or job", err)
		}
	}
	for _, raw = range []string{`{"enabled":true,"notice":{"kind":"TEAM","id":"x","lease":"y"}}`,
		fmt.Sprintf(`{"enabled":true,"notice":{"kind":"URL","id":%q,"lease":%q}}`, jobID, lease)} {
		if r, err := feed.poll(t.Context()); err != errProtocol || r != nil || calls != 0 {
			t.Error("invalid notice accepted")
		}
	}
	raw = fmt.Sprintf(`{"enabled":true,"notice":{"kind":"TEAM","id":%q,"lease":%q,"url":"file://untrusted","body":"secret"}}`, jobID, lease)
	for _, outcome := range []string{"FAILED", "SHOWN", "SHOWN"} {
		if r, err := feed.poll(t.Context()); err != nil || r == nil || r.Outcome != outcome {
			t.Fatalf("unexpected outcome %v", err)
		}
	}
	if calls != 2 {
		t.Fatal("wrong duplicate handling")
	}
	path := w.s.notificationPath()
	if !private(path, false) {
		t.Fatal("ledger is not private")
	}
	data, err := os.ReadFile(path)
	if err != nil || strings.Contains(string(data), "secret") || strings.Contains(string(data), lease) {
		t.Fatal("unsafe ledger")
	}
	fresh := notificationFeed{store: w.s, api: w.api, device: deviceID, post: feed.post}
	fresh.restore()
	raw = strings.Replace(raw, lease, deviceID, 1)
	if r, err := fresh.poll(t.Context()); err != nil || r.Outcome != "SHOWN" || r.Lease != deviceID || calls != 2 {
		t.Fatal("restart replay")
	}
	other := notificationFeed{store: w.s, api: w.api, device: lease}
	other.restore()
	if len(other.seen) != 0 {
		t.Fatal("ledger transferred to another pairing")
	}
	if w.s.forgetNotifications() != nil {
		t.Fatal("cannot clear ledger")
	}
	if _, err = os.Stat(path); !os.IsNotExist(err) {
		t.Fatal("ledger not removed")
	}
}

func TestNotificationAckRetryAndIndependentPolling(t *testing.T) {
	w := fixture(t)
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		calls, acks, polls := 0, 0, 0
		var first string
		w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
			switch r.URL.Path {
			case apiPath + "/notifications/poll":
				polls++
				if polls == 1 {
					return reply(503, "")
				}
				return reply(200, fmt.Sprintf(`{"enabled":true,"notice":{"id":%q,"lease":%q,"kind":"TEST"}}`, jobID, lease))
			case apiPath + "/notifications/receipt":
				acks++
				raw, _ := io.ReadAll(r.Body)
				var receipt delivery
				if json.Unmarshal(raw, &receipt) != nil || receipt != (delivery{jobID, lease, "SHOWN"}) {
					t.Error("incorrect receipt")
				}
				if acks == 1 {
					first = string(raw)
					return reply(502, "")
				}
				if string(raw) != first {
					t.Error("changed receipt")
				}
				cancel()
				return reply(200, `{"accepted":true}`)
			}
			t.Error("unexpected route")
			return reply(403, "")
		})
		feed := notificationFeed{store: w.s, api: w.api, device: deviceID, post: func(_ context.Context, _ string, test bool) bool {
			calls++
			return test
		}}
		before := time.Now()
		feed.run(ctx, nil)
		if calls != 1 || acks != 2 || polls != 2 || time.Since(before) < 2*time.Second {
			t.Fatal("replayed OS call or missing retry")
		}
	})
}

func TestOnlyApprovedUnifiedDevicePollsForNotifications(t *testing.T) {
	for _, enabled := range []bool{false, true} {
		w := fixture(t)
		w.d.Unified, w.d.Approved = enabled, true
		synctest.Test(t, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			var polls int
			w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
				switch r.URL.Path {
				case apiPath + "/wake":
					return reply(503, "")
				case apiPath + "/claim":
					return reply(200, `{"state":"ACTIVE","grants":{"meetings":false,"browser":false}}`)
				case apiPath + "/notifications/poll":
					polls++
					return reply(200, `{"enabled":false}`)
				}
				t.Error("unexpected route", r.URL.Path)
				return reply(400, "")
			})
			go func() { time.Sleep(61 * time.Second); cancel() }()
			w.run(ctx)
			if (enabled && (polls < 2 || polls > 3)) || (!enabled && polls != 0) {
				t.Fatal("scope or cadence", polls)
			}
		})
	}
}

func TestNotificationReadOnlyLedgerDoesNotBlockCredentialRemoval(t *testing.T) {
	w := fixture(t)
	if err := w.s.save(w.d); err != nil {
		t.Fatal(err)
	}
	// Unexpected nonempty directories cannot be removed by the file cleaner.
	for _, suffix := range []string{"", ".tmp"} {
		p := w.s.notificationPath() + suffix
		if os.Mkdir(p, 0700) != nil || os.WriteFile(p+"/other", nil, 0600) != nil {
			t.Fatal("cannot create unreadable ledger")
		}
	}
	lock, err := w.s.lock()
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Close()
	if w.s.clearPairing() != errState {
		t.Fatal("missing cleanup warning")
	}
	if _, err = os.Lstat(w.s.path()); !os.IsNotExist(err) {
		t.Fatal("credential not removed")
	}
}

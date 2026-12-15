package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"databuddy/local-agent/internal/welink"
)

func seriesFixture(t *testing.T) (*worker, *welink.Connector) {
	t.Helper()
	w := fixture(t)
	path := filepath.Join(t.TempDir(), "cli.json")
	writeCLI(t, path, "local:alice", map[string][]string{
		"IDENTITY": {"probe-pairing"}, "LIST": {"probe-list"}, "IMPORT": {"probe-import"},
	}, nil)
	c, err := welink.Load(path)
	if err != nil {
		t.Fatal(err)
	}
	w.d.ConfigPath = path
	w.d.ConfigDigest = c.ConfigDigest()
	return w, c
}

// Exercise HTTPS and the real worker/subprocess boundary. A complete date
// listing must never appear on the wire, nor may the desktop read a transcript
// until it receives a separate IMPORT lease from the authenticated queue.
func TestWorkerDiscoversOnlySelectedSeries(t *testing.T) {
	w, _ := seriesFixture(t)
	var plans, claims, ready, reports atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != w.d.authorization() || r.URL.RawQuery != "" {
			t.Error("request not bound to agent")
		}
		if r.URL.Path == apiPath+"/wake" {
			rw.WriteHeader(503)
			return
		}
		body, err := io.ReadAll(r.Body)
		if err != nil || strings.Contains(string(body), "hidden") || strings.Contains(string(body), "local:alice") ||
			strings.Contains(string(body), "private") || strings.Contains(string(body), "secret") {
			t.Error("private data crossed workstation boundary")
		}
		switch r.URL.Path {
		case apiPath + "/claim":
			switch claims.Add(1) {
			case 1:
				// Manual work always has priority over discovery.
				fmt.Fprintf(rw, `{"state":"ACTIVE","job":{"id":"%s","kind":"LIST","lease":"%s","input":{"date":"2026-01-04"}}}`, deviceID, lease)
			case 2, 3, 4:
				fmt.Fprint(rw, `{"state":"ACTIVE"}`)
			case 5:
				if ready.Load() != 1 {
					t.Error("queue polled unexpectedly")
				}
				fmt.Fprintf(rw, `{"state":"ACTIVE","job":{"id":"%s","kind":"IMPORT","lease":"%s","input":{"meetingId":"weekly-m1","automatic":"1"}}}`, jobID, lease)
			default:
				rw.WriteHeader(401)
			}
		case apiPath + "/series":
			if string(body) != "{}" || claims.Load() != 2 || plans.Add(1) != 1 || reports.Load() != 1 {
				t.Error("unexpected discovery")
			}
			fmt.Fprintf(rw, `{"rules":[{"id":"%s","version":3,"since":"2025-12-01T13:00:00.000Z","seriesHash":"%x"}],"dates":["2026-01-07"]}`, jobID, sha256.Sum256([]byte("SERIES\nweekly")))
		case apiPath + "/series/ready":
			var event welink.ReadyMeeting
			dec := json.NewDecoder(strings.NewReader(string(body)))
			dec.DisallowUnknownFields()
			if dec.Decode(&event) != nil || event.BindingID != jobID || event.Version != 3 || event.MeetingID != "weekly-m1" || event.SeriesID != "weekly" ||
				event.HeldAt != "2026-01-07T03:00:00Z" || event.EndedAt != "2026-01-07T04:00:00Z" || event.Title != "周会" || ready.Add(1) != 1 {
				t.Error("wrong or extra completion metadata")
			}
			fmt.Fprint(rw, `{"accepted":true}`)
		case apiPath + "/receipt":
			var r receipt
			if json.Unmarshal(body, &r) != nil || r.Outcome != "SUCCESS" || r.Lease != lease {
				t.Error("invalid receipt")
			}
			switch reports.Add(1) {
			case 1:
				if r.ID != deviceID || string(r.Result) != `{"meetings":[]}` {
					t.Error("manual query failed")
				}
			case 2:
				if ready.Load() != 1 || r.ID != jobID || string(r.Result) != `{"text":"已获授权的转写"}` {
					t.Error("bad import")
				}
			default:
				t.Error("extra receipt")
			}
			fmt.Fprint(rw, `{"accepted":true}`)
		default:
			t.Error("unexpected route")
			rw.WriteHeader(404)
		}
	}))
	defer server.Close()
	w.d.Server = server.URL
	w.d.CA = caPEM(server)
	var err error
	w.api, err = newAPI(w.d, false)
	if err != nil {
		t.Fatal(err)
	}
	ctx, stop := context.WithTimeout(t.Context(), 35*time.Second)
	defer stop()
	if err = w.run(ctx); err != errRevoked || reports.Load() != 2 || ready.Load() != 1 || plans.Load() != 1 {
		t.Fatalf("discovery did not honor authority, err=%v plans=%d ready=%d reports=%d", err, plans.Load(), ready.Load(), reports.Load())
	}
}

func TestNoSeriesLookupWithoutActiveSchedule(t *testing.T) {
	w, c := seriesFixture(t)
	for _, body := range []string{
		`{"rules":[],"dates":["2026-01-07"]}`,
		`{"rules":[{}],"dates":[]}`,
		`{"rules":[{}],"dates":["2026-01-07","2026-01-07"]}`,
		`{"rules":[{}],"dates":["2026-01-07","2026-01-08","2026-01-09","2026-01-10"]}`,
		`{"rules":[{}],"dates":["2026-01-99"]}`,
		"",
	} {
		calls := 0
		w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
			calls++
			if r.URL.Path != apiPath+"/series" {
				t.Fatal("unexpected call")
			}
			if body == "" {
				return reply(503, "")
			}
			return reply(200, body)
		})
		var scan seriesScan
		start := time.Now()
		for range 8 {
			if more, err := scan.step(t.Context(), w, c); err != nil || more {
				t.Fatal("invalid or empty plan accepted", err)
			}
		}
		if calls != 1 || scan.next.Before(start.Add(170*time.Second)) || scan.next.After(time.Now().Add(190*time.Second)) {
			t.Fatal("unexpected polling interval")
		}
	}
}

func TestSeriesCannotReportAfterGrantChanges(t *testing.T) {
	w, c := seriesFixture(t)
	requests := 0
	w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
		requests++
		if r.URL.Path != apiPath+"/series" {
			t.Fatal("posted stale data")
		}
		return reply(200, `{"rules":[],"dates":[]}`)
	})
	scan := seriesScan{next: time.Now().Add(-time.Minute), ready: []welink.ReadyMeeting{{MeetingID: "hidden"}}}
	if more, err := scan.step(t.Context(), w, c); err != nil || more || requests != 1 || scan.ready != nil {
		t.Fatal("stale after sleep")
	}
	scan.ready = []welink.ReadyMeeting{{MeetingID: "not-authorized"}}
	w.d.ConfigDigest = [32]byte{}
	if more, err := scan.step(t.Context(), w, c); err != errChanged || more || requests != 1 {
		t.Fatal("changed connector not blocked")
	}
}

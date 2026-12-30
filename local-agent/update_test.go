package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestReleaseRequiresSameScopeAndIncreasingFullStamp(t *testing.T) {
	prefix := "db1-" + strings.Repeat("a", 64) + "-"
	old := prefix + "1770000000000000000-full"
	next := prefix + "1770000000000000001-full"
	if !newer(old, next) {
		t.Fatal("compatible update rejected")
	}
	for _, invalid := range []string{old, "", prefix + "1769999999999999999-full", strings.Replace(next, "a", "b", 1),
		prefix + "1770000000000000001-lite", next + "\n", strings.Replace(next, "db1", "db2", 1)} {
		if newer(old, invalid) {
			t.Fatalf("accepted %q", invalid)
		}
	}
	if newer("", next) || releasePattern.MatchString(prefix+"1770000000000000000-lite") {
		t.Fatal("accepted invalid installed release")
	}
}

func TestUpdateDownloadOnlyFromPairedTLSOrigin(t *testing.T) {
	w := fixture(t)
	const binary = "MZinstaller"
	good := updateInfo{fmt.Sprintf("%x", sha256.Sum256([]byte(binary))), int64(len(binary))}
	if (updateInfo{good.SHA256, 512<<20 + 1}).valid() || (updateInfo{"", 123}).valid() {
		t.Fatal("invalid release accepted")
	}
	for _, kind := range []string{"ok", "short", "digest", "rotated", "redirect"} {
		t.Run(kind, func(t *testing.T) {
			srv := httptest.NewTLSServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
				if r.Method != "POST" || r.URL.RequestURI() != apiPath+"/update" || r.Header.Get("Authorization") != w.d.authorization() {
					t.Error("unsafe update request")
				}
				var body map[string]string
				if json.NewDecoder(r.Body).Decode(&body) != nil || body["target"] != "windows-amd64" || body["sha256"] != good.SHA256 {
					t.Error("unexpected update target or release")
				}
				switch kind {
				case "short":
					fmt.Fprint(rw, "MZ")
				case "digest":
					fmt.Fprint(rw, strings.ToUpper(binary))
				case "rotated":
					rw.WriteHeader(409)
				case "redirect":
					http.Redirect(rw, r, "/unsafe", 307)
				default:
					fmt.Fprint(rw, binary)
				}
			}))
			defer srv.Close()
			w.api.base = srv.URL + apiPath
			w.api.client.Transport = srv.Client().Transport
			dest := filepath.Join(t.TempDir(), "installer")
			err := w.api.downloadTo(t.Context(), good, dest, new(atomic.Int64))
			if kind == "ok" {
				if err != nil || !matchesFile(dest, good.SHA256) {
					t.Fatal("download failed", err)
				}
				if w.api.downloadTo(t.Context(), good, dest, new(atomic.Int64)) == nil {
					t.Fatal("overwrote destination")
				}
			} else if err == nil || private(dest, false) {
				t.Fatalf("unsafe file after %s", kind)
			}
		})
	}
}

func TestHandoffAndTimeoutAreExclusive(t *testing.T) {
	dir := t.TempDir()
	queue := updateQueue{dir: dir}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if awaitHandoff(ctx, dir) || queue.handoff(t.Context(), &browserChild{}) {
		t.Fatal("stale handoff")
	}
	ctx, cancel = context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	result := make(chan bool, 1)
	go func() { result <- awaitHandoff(ctx, dir) }()
	for !private(filepath.Join(dir, "ready"), false) && ctx.Err() == nil {
		time.Sleep(time.Millisecond)
	}
	if !queue.handoff(ctx, &browserChild{}) || !<-result || queue.handoff(ctx, &browserChild{}) {
		t.Fatal("handoff must be consumed exactly once")
	}
}

func TestCrashedInstallerCannotStopWorker(t *testing.T) {
	q := updateQueue{dir: t.TempDir()}
	if err := os.WriteFile(filepath.Join(q.dir, "ready"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 150*time.Millisecond)
	defer cancel()
	if q.handoff(ctx, &browserChild{}) || private(filepath.Join(q.dir, "commit"), false) {
		t.Fatal("abandoned offer stopped worker")
	}
}

func TestRuntimeSwapRollbackPreservesPrivateState(t *testing.T) {
	dir := t.TempDir()
	r := runtimeSwap{filepath.Join(dir, "app"), filepath.Join(dir, "stage"), filepath.Join(dir, "backup")}
	write := func(dir, name, value string) {
		if os.MkdirAll(dir, 0700) != nil || os.WriteFile(filepath.Join(dir, name), []byte(value), 0600) != nil {
			t.Fatal("write")
		}
	}
	check := func(dir, name, value string) {
		data, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil || string(data) != value {
			t.Fatalf("failed to preserve %s", name)
		}
	}
	write(dir, "device.dat", "private")
	write(r.app, "version", "old")
	if r.install() == nil {
		t.Fatal("missing stage accepted")
	}
	check(r.app, "version", "old")
	write(r.stage, "version", "new")
	if err := r.install(); err != nil {
		t.Fatal(err)
	}
	check(r.app, "version", "new")
	if err := r.restore(); err != nil {
		t.Fatal(err)
	}
	check(r.app, "version", "old")
	check(dir, "device.dat", "private")
}

func TestUpdateCheckPhasesAndByteProgress(t *testing.T) {
	release := updateInfo{strings.Repeat("f", 64), 1000}
	if checkPhase(release, nil, release.SHA256, "") != "CURRENT" ||
		checkPhase(release, nil, "", release.SHA256) != "INCOMPATIBLE" ||
		checkPhase(release, nil, "", "") != "" || checkPhase(updateInfo{}, nil, "", "") != "UNPUBLISHED" ||
		checkPhase(release, errRetry, "", "") != "CHECK_FAILED" || checkPhase(updateInfo{Size: 100}, nil, "", "") != "CHECK_FAILED" {
		t.Fatal("incorrect check state")
	}
	var total atomic.Int64
	counter := downloadCounter{&total}
	_, _ = counter.Write(make([]byte, 125))
	_, _ = counter.Write(make([]byte, 375))
	if downloadPercent(total.Load(), 1000) != 50 || downloadPercent(1000, 1000) != 99 || downloadPercent(0, 0) != 0 {
		t.Fatal("download progress is not derived from written bytes")
	}
}

func TestUpdateReportsStayOnPairedEndpointAndCannotBlockUpgrade(t *testing.T) {
	w := fixture(t)
	const body = "MZsigned"
	next := updateInfo{fmt.Sprintf("%x", sha256.Sum256([]byte(body))), int64(len(body))}
	reports := make(chan updateReport, 8)
	old := strings.Repeat("c", 64)
	srv := httptest.NewTLSServer(http.HandlerFunc(func(rw http.ResponseWriter, req *http.Request) {
		if req.Header.Get("Authorization") != w.d.authorization() || req.Method != "POST" {
			t.Error("wrong authentication")
		}
		switch req.RequestURI {
		case apiPath + "/update":
			fmt.Fprint(rw, body)
		case apiPath + "/update/status":
			var report updateReport
			dec := json.NewDecoder(req.Body)
			dec.DisallowUnknownFields()
			if dec.Decode(&report) != nil || report.Version != version || report.Installed != old {
				t.Error("bad status envelope")
			}
			reports <- report
			rw.WriteHeader(404) // Older control plane. Optional reporting cannot break the download.
		default:
			t.Error("unexpected route")
		}
	}))
	defer srv.Close()
	w.api.base = srv.URL + apiPath
	w.api.client.Transport = srv.Client().Transport
	r := updateReporter{api: w.api, installed: old}
	updateReporter{api: w.api, installed: "invalid"}.send(t.Context(), "INSTALLING", next.SHA256, nil)
	r.status(t.Context(), "CHECKING")
	dest := filepath.Join(t.TempDir(), "package")
	if r.download(t.Context(), next, dest) != nil || !matchesFile(dest, next.SHA256) {
		t.Fatal("status failure blocked download")
	}
	r.send(t.Context(), "PREPARING", next.SHA256, nil)
	if len(reports) != 3 {
		t.Fatal("missing reports")
	}
	if (<-reports).Phase != "CHECKING" {
		t.Fatal("wrong first phase")
	}
	if download := <-reports; download.Phase != "DOWNLOADING" || download.Progress == nil || *download.Progress != 0 {
		t.Fatal("missing zero progress")
	}
	if prepare := <-reports; prepare.Phase != "PREPARING" || prepare.Target != next.SHA256 {
		t.Fatal("wrong target")
	}
}

func TestManualUpdateWakeAndBackoff(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	q := updateQueue{checks: make(chan struct{})}
	id := "529db92c-5485-47ef-ac8d-e069be5f38ee"
	q.request(id) // busy, no receiver
	q.request("https://example.invalid")
	if q.lastCheck != "" {
		t.Fatal("lost retry or accepted malformed id")
	}
	woke := make(chan bool, 1)
	go func() { woke <- wait(ctx, 6*time.Hour, q.checks) }()
	for q.lastCheck == "" && ctx.Err() == nil {
		q.request(id)
		time.Sleep(time.Millisecond)
	}
	if !<-woke {
		t.Fatal("manual request failed to wake updater")
	}
	q.checks = make(chan struct{}, 1)
	q.request(id)
	q.request("invalid")
	if len(q.checks) != 0 || wait(ctx, time.Millisecond, q.checks) {
		t.Fatal("duplicate or timer triggered manual check")
	}
	attempt := filepath.Join(t.TempDir(), "last-update-attempt")
	digest := strings.Repeat("a", 64)
	if err := os.WriteFile(attempt, []byte(digest), 0600); err != nil {
		t.Fatal(err)
	}
	if !deferDownload(attempt, digest, false) || deferDownload(attempt, digest, true) || deferDownload(attempt, strings.Repeat("b", 64), false) {
		t.Fatal("automatic rollback guard or explicit retry broken")
	}
}

func TestUpdateCapabilityOnlyOnEligibleClaims(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Databuddy-Update-Check") == "1" {
			if r.URL.Path != apiPath+"/claim" {
				t.Error("capability on non-claim")
			}
			fmt.Fprint(w, `{"state":"ACTIVE","updateCheck":"529db92c-5485-47ef-ac8d-e069be5f38ee","job":{"kind":"MINUTES"}}`)
		} else {
			fmt.Fprint(w, "{}")
		}
	}))
	defer server.Close()
	api := API{base: server.URL + apiPath, client: server.Client()}
	var next claim
	if api.post(t.Context(), "/claim", nil, &next) != nil || next.UpdateCheck != "" {
		t.Fatal("unsupported client")
	}
	api.updateChecks = true
	if api.post(t.Context(), "/claim", nil, &next) != nil || !uuid.MatchString(next.UpdateCheck) || next.Job == nil || next.Job.Kind != "MINUTES" {
		t.Fatal("claim lost update check or normal job")
	}
	if api.post(t.Context(), "/update/check", nil, &next) != nil {
		t.Fatal("request failed")
	}
}

func TestDownloadDetailsNegotiationAndLocalUpdateDisplay(t *testing.T) {
	w := fixture(t)
	var requests atomic.Int32
	srv := httptest.NewTLSServer(http.HandlerFunc(func(rw http.ResponseWriter, req *http.Request) {
		if req.RequestURI != apiPath+"/update/status" || req.Method != "POST" || req.Header.Get("Authorization") != w.d.authorization() {
			t.Error("unpaired read or write")
		}
		var body map[string]any
		if err := json.NewDecoder(req.Body).Decode(&body); err != nil {
			t.Error(err)
		}
		switch requests.Add(1) {
		case 1:
			if body["phase"] != "CHECKING" || len(body) != 3 {
				t.Error("negotiation not backward compatible")
			}
			fmt.Fprint(rw, `{"accepted":true,"details":true}`)
		case 2:
			if body["phase"] != "DOWNLOADING" || body["progress"] != 46.0 || body["downloadedBytes"] != 4600.0 ||
				body["totalBytes"] != 10000.0 || body["bytesPerSecond"] != 100.0 {
				t.Error("inconsistent progress")
			}
			fmt.Fprint(rw, `{"accepted":true}`)
		case 3:
			if body["read"] != true || len(body) != 1 {
				t.Error("status lookup cannot issue a check or name another computer")
			}
			fmt.Fprint(rw, `{"online":true,"update":{"phase":"UPDATED","version":"v3","reportedAt":"2026-03-12T09:00:00Z"}}`)
		default:
			t.Error("unexpected request")
		}
	}))
	defer srv.Close()
	w.api.base = srv.URL + apiPath
	w.api.client.Transport = srv.Client().Transport
	r := updateReporter{api: w.api, installed: strings.Repeat("c", 64), events: make(chan updateSnapshot, 1)}
	r.details = r.send(t.Context(), "CHECKING", "", nil)
	r.measure(t.Context(), 4600, 10000, 100)
	latest := <-r.events
	if !strings.Contains(latest.text(time.Now()), "下载约剩 54 秒") || !strings.Contains(latest.text(time.Now()), "46%") {
		t.Fatalf("expected live progress, got %q", latest.text(time.Now()))
	}
	if strings.Contains(latest.text(time.Now().Add(time.Minute)), "约剩") {
		t.Fatal("stale ETA")
	}
	latest.Online = false
	if strings.Contains(latest.text(time.Now()), "约剩") {
		t.Fatal("offline ETA")
	}
	view, err := w.api.readUpdate(t.Context())
	if err != nil || !strings.Contains(view.text(time.Now()), "更新成功 · v3") {
		t.Fatal("missing acknowledged restart")
	}
	view.Update.Version = "do not echo\x1b[32m"
	view.Update.Phase = "bad status"
	if view.text(time.Now()) != "暂无更新信息" {
		t.Fatal("untrusted text in status")
	}
}

func TestSlowDownloadPublishesSubFivePercentProgressBeforeFinish(t *testing.T) {
	w := fixture(t)
	body := strings.Repeat("0123456789", 1000)
	next := updateInfo{fmt.Sprintf("%x", sha256.Sum256([]byte(body))), int64(len(body))}
	progress := make(chan struct{}, 1)
	server := httptest.NewTLSServer(http.HandlerFunc(func(rw http.ResponseWriter, req *http.Request) {
		switch req.URL.Path {
		case apiPath + "/update":
			rw.Header().Set("Content-Length", "10000")
			fmt.Fprint(rw, body[:100])
			rw.(http.Flusher).Flush()
			select {
			case <-progress:
			case <-time.After(15 * time.Second):
				t.Error("no live progress before end of transfer")
			}
			fmt.Fprint(rw, body[100:])
		case apiPath + "/update/status":
			var report updateReport
			if json.NewDecoder(req.Body).Decode(&report) != nil || report.Downloaded == nil || report.Rate == nil ||
				report.Progress == nil || report.Total != 10000 || *report.Progress >= 100 {
				t.Error("invalid measurement")
			} else if *report.Progress == 1 && *report.Downloaded == 100 && *report.Rate > 0 {
				select {
				case progress <- struct{}{}:
				default:
				}
			}
			fmt.Fprint(rw, `{"accepted":true,"details":true}`)
		default:
			t.Error("unexpected route")
		}
	}))
	defer server.Close()
	w.api.base = server.URL + apiPath
	w.api.client.Transport = server.Client().Transport
	r := updateReporter{api: w.api, installed: strings.Repeat("c", 64), details: true}
	path := filepath.Join(t.TempDir(), "package")
	if err := r.download(t.Context(), next, path); err != nil || !matchesFile(path, next.SHA256) {
		t.Fatal("download or digest verification failed", err)
	}
}

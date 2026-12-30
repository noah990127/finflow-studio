package main

import (
	"context"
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
	"time"
)

func TestDuplicateStartDoesNotInterruptLaunchOrRunningWorker(t *testing.T) {
	s := fixture(t).s
	guard, err := (store{dir: filepath.Join(s.dir, "interactive-start")}).lock()
	if err != nil {
		t.Fatal(err)
	}
	// Neither an installer relaunch nor an arbitrary URL can restart pairing,
	// touch the profile or interrupt an existing interactive sign-in.
	for _, link := range []bool{false, true} {
		if err := s.openDesktop(t.Context(), link); err != nil {
			t.Fatal(err)
		}
	}
	guard.Close()
	work, err := s.lock()
	if err != nil {
		t.Fatal(err)
	}
	defer work.Close()
	if err := os.WriteFile(s.marker(), []byte("1"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.openDesktop(t.Context(), true); err != nil {
		t.Fatal(err)
	}
	if !s.running() {
		t.Fatal("duplicate launch interrupted worker")
	}
	if _, err := s.load(); !errors.Is(err, errNotPaired) {
		t.Fatal("created a device without approval", err)
	}
}

func TestLocalConsentProofAndDecline(t *testing.T) {
	const origin = "https://studio.example"
	nonce := proof("fresh")
	for _, cancel := range []bool{true, false} {
		d := fixture(t).d
		offer := newOffer()
		h := discovery(origin, "", d.fingerprint(), d.Actor, offer, nil)
		call := func(action, body string, status int) map[string]string {
			t.Helper()
			r := httptest.NewRequest("POST", "/v1/"+action, strings.NewReader(fmt.Sprintf("%q", body)))
			r.RemoteAddr = "127.0.0.1:4567"
			r.Host = discoveryHost
			r.Header.Set("Origin", origin)
			r.Header.Set("Content-Type", "application/json")
			result := httptest.NewRecorder()
			h.ServeHTTP(result, r)
			if result.Code != status {
				t.Fatalf("%s returned %d", action, result.Code)
			}
			var got map[string]string
			if status == 200 && json.Unmarshal(result.Body.Bytes(), &got) != nil {
				t.Fatal("invalid discovery response")
			}
			return got
		}
		first := call("discover", nonce, 200)
		call("connect", first["challenge"], 204)
		if v := call("discover", nonce, 200); v["state"] != "ready" || v["proof"] != first["proof"] {
			t.Fatal("premature consent")
		}
		if cancel {
			offer.declined.Store(true)
			v := call("discover", nonce, 200)
			if len(v) != 2 || v["state"] != "declined" || v["proof"] != first["proof"] {
				t.Fatal("unbound cancellation")
			}
			select {
			case <-offer.noticed:
			default:
				t.Fatal("did not register delivery")
			}
		} else {
			offer.confirmed.Store(&d.ID)
			for _, token := range []string{nonce, proof("another tab")} {
				v := call("discover", token, 200)
				if len(v) != 2 || v["state"] != "paired" || v["proof"] != proof(token+":"+d.ID+":"+d.fingerprint()) {
					t.Fatal("no fresh consent proof")
				}
			}
		}
		call("connect", first["challenge"], 409)
		call("account", proof("welink:"+d.ID+":"+d.fingerprint()), 403)
	}
}

func TestRegistrationRetriesOnlySameRequestAfterTransientError(t *testing.T) {
	var attempts atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(r.Body)
		if err != nil || r.URL.Path != apiPath+"/pair" || r.Header.Get("Authorization") != "" || string(body) != `{"code":"same","secret":"unchanged"}` {
			t.Error("changed request")
		}
		switch attempts.Add(1) {
		case 1:
			w.WriteHeader(http.StatusServiceUnavailable)
		case 2:
			fmt.Fprint(w, `{"actor":"alice"}`)
		default:
			w.WriteHeader(http.StatusForbidden)
		}
	}))
	defer server.Close()
	a, err := newAPI(&device{Server: server.URL, CA: caPEM(server)}, false)
	if err != nil {
		t.Fatal(err)
	}
	defer a.client.CloseIdleConnections()
	req := map[string]string{"code": "same", "secret": "unchanged"}
	var response struct{ Actor string }
	if err := a.registerDesktop(t.Context(), req, &response); err != nil || response.Actor != "alice" || attempts.Load() != 2 {
		t.Fatal("transient registration failed", err)
	}
	if err := a.registerDesktop(t.Context(), req, &response); !errors.Is(err, errRefused) || attempts.Load() != 3 {
		t.Fatal("retried refused enrollment", err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := a.registerDesktop(ctx, req, &response); !errors.Is(err, context.Canceled) || attempts.Load() != 3 {
		t.Fatal("request after cancellation", err)
	}
}

func TestEnterpriseWaitsForWebWithoutReadingStdin(t *testing.T) {
	offer := newOffer()
	old := os.Stdin
	os.Stdin = nil
	defer func() { os.Stdin = old }()
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if code, err := readCode(ctx, offer); code != "" || !errors.Is(err, context.Canceled) {
		t.Fatal("cancelled browser request accepted", err)
	}
	close(offer.claimed)
	if code, err := readCode(t.Context(), offer); code != offer.code || err != nil {
		t.Fatal("web connection required terminal input", err)
	}
}

func TestEnrollmentRetriesTransientPortConflict(t *testing.T) {
	attempts := 0
	stopped := false
	listen := func() (func(), bool) {
		attempts++
		return func() { stopped = true }, attempts == 2
	}
	stop, err := listenForEnrollment(t.Context(), listen)
	if err != nil || attempts != 2 || stopped {
		t.Fatal("did not recover after port conflict", err)
	}
	stop()
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := listenForEnrollment(ctx, listen); !errors.Is(err, context.Canceled) || attempts != 2 || !stopped {
		t.Fatal("did not stop on cancellation", err)
	}
}

func TestWorkerCanRecoverDiscoveryWithoutBlockingOrRestarting(t *testing.T) {
	listening := make(chan struct{})
	attempts := 0
	closed := false
	stop := keepDiscovery(func() (func(), bool) {
		attempts++
		if attempts < 3 {
			return nil, false
		}
		close(listening)
		return func() { closed = true }, true
	}, time.Millisecond)
	select {
	case <-listening:
	case <-time.After(time.Second):
		stop()
		t.Fatal("worker stopped advertising after port conflict")
	}
	stop()
	if !closed || attempts != 3 {
		t.Fatal("worker listener leaked or retried a successful bind")
	}
}

func TestRevocationMustBeRecheckedWithOldGrant(t *testing.T) {
	d := fixture(t).d
	d.Enterprise, d.Unified, d.Approved, d.LoginIssue = true, true, true, "revoked"
	var status, calls atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != apiPath+"/status" || r.Header.Get("Authorization") != d.authorization() {
			t.Error("must only check status with previous grant")
		}
		calls.Add(1)
		w.WriteHeader(int(status.Load()))
		fmt.Fprint(w, `{"state":"ACTIVE"}`)
	}))
	defer server.Close()
	d.Server, d.CA = server.URL, caPEM(server)
	origin, digest, stamp := studioOrigin, enterpriseDigest, updateStamp
	defer func() { studioOrigin, enterpriseDigest, updateStamp = origin, digest, stamp }()
	studioOrigin, enterpriseDigest = d.Server, strings.Repeat("a", 64)
	updateStamp = "db1-" + enterpriseDigest + "-1770000000000000000-full"
	for _, check := range []struct {
		code  int32
		renew bool
		err   error
	}{{503, false, errRetry}, {200, false, nil}, {403, true, nil}, {401, true, nil}} {
		status.Store(check.code)
		if ok, err := stillRevoked(t.Context(), d); ok != check.renew || !errors.Is(err, check.err) {
			t.Fatal("unsafe credential renewal", check.code, ok, err)
		}
	}
	d.Pending = &receipt{ID: deviceID, Lease: deviceID}
	if ok, err := stillRevoked(t.Context(), d); ok || err == nil || calls.Load() != 4 {
		t.Fatal("renewing with unconfirmed send")
	}
	d.Pending = nil
	studioOrigin = "https://other.example"
	if ok, err := stillRevoked(t.Context(), d); ok || err == nil || calls.Load() != 4 {
		t.Fatal("renewing from a different installation")
	}
}

func TestRenewalRequiresExistingRevokedAccountWithoutPendingSend(t *testing.T) {
	w := fixture(t)
	old := w.d
	old.Approved, old.Enterprise, old.Unified, old.LoginIssue = true, true, true, "revoked"
	old.LastSend, old.LoginDigest = "sent", "prior-binary"
	next := device{Actor: old.Actor, Server: old.Server, Enterprise: true}
	if err := w.s.save(old); err != nil {
		t.Fatal(err)
	}
	if err := w.s.checkRenewal(old, &next); err != nil || next.LastSend != old.LastSend || next.LoginDigest != old.LoginDigest ||
		next.Approved || next.AutoStart || next.Secret != "" || next.ID != "" {
		t.Fatal("unsafe recovery", err)
	}
	if stored, err := w.s.load(); err != nil || stored.authorization() != old.authorization() {
		t.Fatal("changed original before consent", err)
	}
	for _, edit := range []func(*device){
		func(d *device) { d.Server = "https://other.example" },
		func(d *device) { d.Actor = "other" },
		func(d *device) { d.AutoStart = true },
		func(d *device) { d.LoginIssue = "" },
		func(d *device) { d.Approved = false },
		func(d *device) { d.Unified = false },
		func(d *device) { d.Enterprise = false },
		func(d *device) { d.Pending = &receipt{ID: deviceID, Lease: deviceID} },
		func(d *device) { d.Secret = strings.Repeat("B", 42) + "A" },
	} {
		replaced := *old
		edit(&replaced)
		if err := w.s.save(&replaced); err != nil {
			t.Fatal(err)
		}
		if err := w.s.checkRenewal(old, &next); err == nil {
			t.Fatal("replaced incompatible device")
		}
	}
}

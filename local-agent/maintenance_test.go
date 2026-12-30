package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"databuddy/local-agent/internal/welink"
)

func TestInstallCancellationRequiresConsentAndBackgroundLock(t *testing.T) {
	s := store{dir: filepath.Join(t.TempDir(), "device")}
	current, err := s.lock()
	if err != nil {
		t.Fatal(err)
	}
	defer current.Close()
	if _, running, err := s.installLock(t.Context(), true); !errors.Is(err, errLocked) || running {
		t.Fatal("interrupted foreground owner", err)
	}
	if err = os.WriteFile(s.marker(), []byte(strconv.Itoa(os.Getpid())), 0600); err != nil {
		t.Fatal(err)
	}
	if _, _, err = s.installLock(t.Context(), false); !errors.Is(err, errApproval) || !private(s.marker(), false) {
		t.Fatal("silent install interrupted active work", err)
	}
	ctx, stop := context.WithCancel(t.Context())
	stop()
	if _, _, err = s.installLock(ctx, true); !errors.Is(err, context.Canceled) || !private(s.marker(), false) {
		t.Fatal("withdrawn request stopped work", err)
	}

	// The owner can still be performing teardown after its stop signal. No
	// installer may enter its critical section before that handle is released.
	exited := make(chan struct{})
	go func() {
		for private(s.marker(), false) && t.Context().Err() == nil {
			time.Sleep(5 * time.Millisecond)
		}
		time.Sleep(150 * time.Millisecond)
		close(exited)
		current.Close()
	}()
	lock, running, err := s.installLock(t.Context(), true)
	if err != nil || !running {
		t.Fatal("confirmed stop failed", err)
	}
	defer lock.Close()
	select {
	case <-exited:
	default:
		t.Fatal("old owner not yet released")
	}
	if _, e := s.lock(); !errors.Is(e, errLocked) {
		t.Fatal("worker could restart during replacement")
	}
}

func TestBusyDeviceRemainsReachableWithoutClaimingMoreWork(t *testing.T) {
	w := fixture(t)
	synctest.Test(t, func(t *testing.T) {
		q := updateQueue{checks: make(chan struct{}, 2)}
		n := 0
		w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
			n++
			if r.URL.Path != apiPath+"/update/poll" || r.Header.Get("Authorization") != w.d.authorization() {
				t.Error("busy poll took work or lost auth")
			}
			return reply(200, `{"updateCheck":"529db92c-5485-47ef-ac8d-e069be5f38ee"}`)
		})
		stop := q.duringWork(t.Context(), w.api)
		time.Sleep(21 * time.Second)
		stop()
		time.Sleep(20 * time.Second)
		if n != 2 || len(q.checks) != 1 {
			t.Fatalf("polls=%d wakes=%d", n, len(q.checks))
		}
	})
}

func TestOnlyApprovedPackageCanStartAndFinishUpdate(t *testing.T) {
	w := fixture(t)
	installed, offer := strings.Repeat("a", 64), strings.Repeat("b", 64)
	var phases []string
	consent := ""
	commit := false
	w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
		switch r.URL.Path {
		case apiPath + "/update/status":
			var s updateReport
			if json.NewDecoder(r.Body).Decode(&s) != nil || s.Phase == "AVAILABLE" && s.Target != offer {
				t.Error("wrong offer")
			}
			phases = append(phases, s.Phase)
			return reply(200, `{"accepted":true}`)
		case apiPath + "/update":
			mode := "1"
			if commit {
				mode = "commit"
			}
			if r.Header.Get("X-Databuddy-Update-Consent") != mode {
				t.Error("missing consent negotiation")
			}
			var fields map[string]string
			if json.NewDecoder(r.Body).Decode(&fields) != nil || len(fields) != 1 || fields["target"] != updateTarget {
				t.Error("check tried to download")
			}
			return reply(200, `{"sha256":"`+offer+`","size":456`+consent+`}`)
		default:
			t.Fatal("unexpected request")
		}
		return nil, errProtocol
	})
	reporter := updateReporter{api: w.api, installed: installed}
	for _, v := range []string{"", `,"approved":false`} {
		consent = v
		if _, ok := reporter.checkOffer(t.Context(), ""); ok || phases[len(phases)-1] != "AVAILABLE" {
			t.Fatal("check authorized an install")
		}
		commit = true
		if w.api.authorizedCommit(t.Context(), offer) {
			t.Fatal("commit trusted missing approval")
		}
		commit = false
	}
	consent = `,"approved":true`
	if got, ok := reporter.checkOffer(t.Context(), ""); !ok || got.SHA256 != offer {
		t.Fatal("missed consent")
	}
	commit = true
	if !w.api.authorizedCommit(t.Context(), offer) || w.api.authorizedCommit(t.Context(), installed) {
		t.Fatal("reused consent for another release")
	}
}

func TestInterruptedSendKeepsUncertainReceipt(t *testing.T) {
	w := fixture(t)
	ctx, stop := context.WithCancel(t.Context())
	defer stop()
	c := &simulatedSend{run: func() (json.RawMessage, error) { stop(); return nil, &welink.Error{Ambiguous: false} }}
	if !errors.Is(w.process(ctx, c, sendJob(), nil), context.Canceled) {
		t.Fatal("send did not stop")
	}
	d, err := w.s.load()
	if err != nil || d.Pending == nil || d.Pending.Outcome != "UNCERTAIN" || d.Pending.Lease != lease || d.LastSend != jobID {
		t.Fatal("lost send or claimed a definite failure", err)
	}
}

func TestSetupSwapFreshRollbackAndForeignDirectories(t *testing.T) {
	base := filepath.Join(t.TempDir(), "Desktop")
	stage := filepath.Join(base, "ns01.tmp")
	mark := func(dir string) {
		if os.MkdirAll(dir, 0700) != nil || os.WriteFile(filepath.Join(dir, "databuddy.desktop"), []byte("Databuddy desktop x64\r\n"), 0600) != nil {
			t.Fatal("fixture")
		}
	}
	mark(stage)
	foreign := filepath.Join(t.TempDir(), "payload.tmp")
	mark(foreign)
	if _, err := prepareInstall(base, foreign); err == nil {
		t.Fatal("outside staging accepted")
	}
	tx, err := prepareInstall(base, stage)
	if err != nil || tx.existing || tx.switchRuntime() != nil || !markedRuntime(tx.app) || tx.rollback() != nil || !markedRuntime(stage) {
		t.Fatal("fresh swap failed", err)
	}
	if err := os.Mkdir(tx.app, 0700); err != nil {
		t.Fatal(err)
	}
	if _, err := prepareInstall(base, stage); err == nil {
		t.Fatal("unowned directory replaced")
	}
	mark(tx.app)
	tx, err = prepareInstall(base, stage)
	if err != nil || !tx.existing || tx.switchRuntime() != nil {
		t.Fatal("upgrade", err)
	}
	cleanRetired(base)
	if !markedRuntime(tx.previous) || tx.rollback() != nil || !markedRuntime(tx.app) {
		t.Fatal("lost backup")
	}
	tx.retire()
	if _, err := os.Lstat(tx.backup); !os.IsNotExist(err) {
		t.Fatal("backup not retired")
	}
}

func TestSharingRetryOnlyForTemporaryLocks(t *testing.T) {
	busy := errors.New("sharing")
	canRetry := func(err error) bool { return err == busy }
	n := 0
	if err := retrySharing(func() error {
		n++
		if n < 3 {
			return busy
		}
		return nil
	}, canRetry, time.Second); err != nil || n != 3 {
		t.Fatal(n, err)
	}
	if err := retrySharing(func() error { return busy }, canRetry, 0); !errors.Is(err, errFilesBusy) || installExit(err) != 22 {
		t.Fatal("lock not diagnosed", err)
	}
	if err := retrySharing(func() error { return errInstallation }, canRetry, 0); err != errInstallation {
		t.Fatal("permanent error masked", err)
	}
}

type interruptedRead struct {
	stop context.CancelFunc
}

func (interruptedRead) Capabilities() []string     { return []string{"LIST"} }
func (interruptedRead) CanReadMinutes(string) bool { return false }
func (c interruptedRead) Execute(context.Context, string, string, json.RawMessage) (json.RawMessage, error) {
	c.stop()
	return json.RawMessage(`{"meetings":[{"private":"sensitive"}]}`), nil
}
func TestBusyReadReleasesOnlyItsLeaseOnStop(t *testing.T) {
	w := fixture(t)
	w.login = true
	ctx, stop := context.WithCancel(t.Context())
	defer stop()
	reports := 0
	w.api.client.Transport = roundTrip(func(req *http.Request) (*http.Response, error) {
		reports++
		var r receipt
		if req.URL.Path != apiPath+"/receipt" || json.NewDecoder(req.Body).Decode(&r) != nil || r.ID != jobID || r.Lease != lease || r.Outcome != "FAILED" || string(r.Result) != "{}" {
			t.Error("interrupted read sent private data or lost lease")
		}
		return reply(200, `{"accepted":true}`)
	})
	err := w.process(ctx, interruptedRead{stop}, &job{ID: jobID, Lease: lease, Kind: "LIST"}, nil)
	if !errors.Is(err, context.Canceled) || reports != 1 {
		t.Fatal(err, reports)
	}
}

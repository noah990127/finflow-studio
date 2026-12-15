//go:build linux || darwin

package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func loginFixture(t *testing.T) (store, *device, string, loginFile) {
	t.Helper()
	exe, entry := temporaryLogin(t)
	s, err := defaultStore()
	if err != nil {
		t.Fatal(err)
	}
	w := fixture(t)
	if err = os.MkdirAll(s.dir, 0700); err != nil {
		t.Fatal(err)
	}
	if err = s.save(w.d); err != nil {
		t.Fatal(err)
	}
	return s, w.d, exe, entry
}

func loginGrant(t *testing.T, d *device, status int, body string, onProbe func()) {
	t.Helper()
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, err := io.ReadAll(r.Body)
		if err != nil || r.Method != "POST" || r.URL.Path != apiPath+"/status" || r.Header.Get("Authorization") != d.authorization() || string(b) != "{}" {
			t.Error("registration may only probe its own grant")
			w.WriteHeader(400)
			return
		}
		if onProbe != nil {
			onProbe()
		}
		w.WriteHeader(status)
		fmt.Fprint(w, body)
	}))
	t.Cleanup(server.Close)
	d.Server, d.CA = server.URL, caPEM(server)
}

func TestLoginConsentIsolation(t *testing.T) {
	s, d, exe, f := loginFixture(t)
	for _, op := range []string{"resume", "background", "enable"} {
		if err := s.manage(t.Context(), op); !errors.Is(err, errNoConsent) {
			t.Fatalf("%s must not grant approval: %v", op, err)
		}
	}
	d.Approved = true // existing pairing from a foreground-only release
	if err := s.save(d); err != nil {
		t.Fatal(err)
	}
	for _, op := range []string{"resume", "background"} {
		if err := s.manage(t.Context(), op); !errors.Is(err, errNoConsent) {
			t.Fatalf("%s activated legacy grant: %v", op, err)
		}
	}
	for _, args := range [][]string{{"background", "--state-dir", s.dir}, {"autostart", "enable", "--state-dir", s.dir}, {"settings", "--state-dir", s.dir}, {"resume", "--allow-loopback-http"}} {
		if command(t.Context(), args) == nil {
			t.Fatal("permitted override", args)
		}
	}
	for _, path := range []string{exe, f.path, s.marker()} {
		if _, err := os.Lstat(path); !os.IsNotExist(err) {
			t.Fatal("unexpected registration", path)
		}
	}
}

func TestLoginActivationDenied(t *testing.T) {
	for _, test := range []struct {
		name string
		code int
		body string
		want error
	}{
		{"cancelled", 200, `{"state":"PENDING"}`, context.Canceled},
		{"revoked", 401, "", errRevoked},
		{"unknown", 200, `{"state":"UNRECOGNIZED"}`, errProtocol},
		{"drift", 200, `{"state":"ACTIVE"}`, errChanged},
		{"save error", 200, `{"state":"ACTIVE"}`, errState},
	} {
		t.Run(test.name, func(t *testing.T) {
			s, d, exe, f := loginFixture(t)
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			loginGrant(t, d, test.code, test.body, func() {
				switch test.name {
				case "cancelled":
					cancel()
				case "drift":
					if err := os.WriteFile(d.ConfigPath, []byte("{}"), 0600); err != nil {
						t.Error(err)
					}
				case "save error":
					if err := os.Mkdir(s.path()+".tmp", 0700); err != nil {
						t.Error(err)
					}
				}
			})
			if err := s.enable(ctx, d, exe); !errors.Is(err, test.want) {
				t.Fatalf("got %v want %v", err, test.want)
			}
			if got, err := s.load(); err != nil || got.Approved || got.AutoStart || d.AutoStart {
				t.Fatal("consent persisted after failure", err)
			}
			for _, path := range []string{exe, f.path, s.marker()} {
				if _, err := os.Lstat(path); !os.IsNotExist(err) {
					t.Fatal("unexpected registration", path)
				}
			}
		})
	}
}

func TestLoginRespectsEditedSettingsAndBinary(t *testing.T) {
	s, d, exe, f := loginFixture(t)
	d.Approved = true
	loginGrant(t, d, 200, `{"state":"ACTIVE"}`, nil)
	if err := s.enable(t.Context(), d, exe); err != nil {
		t.Fatal(err)
	}
	if err := checkLogin(d, exe); err != nil {
		t.Fatal(err)
	}
	if err := s.manage(t.Context(), "background"); !errors.Is(err, errInstallation) {
		t.Fatal("running other than installed copy", err)
	}
	original, err := os.ReadFile(d.ConfigPath)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(d.ConfigPath, append(original, '\n'), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.manage(t.Context(), "resume"); !errors.Is(err, errChanged) {
		t.Fatal("resumed with a changed connector", err)
	}
	if err := os.WriteFile(d.ConfigPath, original, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(exe, []byte("foreign"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.manage(t.Context(), "resume"); !errors.Is(err, errInstallation) {
		t.Fatal("ran modified binary", err)
	}
	if err := s.enable(t.Context(), d, exe); err == nil {
		t.Fatal("overwrote modified binary")
	}
	if err := os.WriteFile(f.path, []byte("disabled"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.manage(t.Context(), "disable"); !errors.Is(err, errLoginConflict) {
		t.Fatal("ignored conflict", err)
	}
	got, err := s.load()
	if err != nil || got.AutoStart || !got.Approved {
		t.Fatal("local consent still active or pairing lost", err)
	}
	if err := s.manage(t.Context(), "forget"); !errors.Is(err, errLoginConflict) {
		t.Fatal("expected changed settings", err)
	}
	if _, err := s.load(); !errors.Is(err, errNotPaired) {
		t.Fatal("credentials retained", err)
	}
	for path, content := range map[string]string{f.path: "disabled", exe: "foreign"} {
		b, err := os.ReadFile(path)
		if err != nil || string(b) != content {
			t.Fatal("foreign content changed", path, err)
		}
	}
}

func TestLoginStaleMarkerAndCleanup(t *testing.T) {
	s, d, exe, f := loginFixture(t)
	loginGrant(t, d, 200, `{"state":"ACTIVE"}`, nil)
	if err := s.enable(t.Context(), d, exe); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(s.marker(), []byte("1"), 0600); err != nil {
		t.Fatal(err)
	}
	if s.running() {
		t.Fatal("stale PID treated as live process")
	}
	if err := s.manage(t.Context(), "forget"); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{s.path(), s.marker(), exe, f.path} {
		if _, err := os.Lstat(path); !os.IsNotExist(err) {
			t.Fatal("unexpected remaining file", path)
		}
	}
	if _, err := os.Stat(filepath.Join(filepath.Dir(d.ConfigPath), "exports")); err != nil {
		t.Fatal("lost export folder")
	}
}

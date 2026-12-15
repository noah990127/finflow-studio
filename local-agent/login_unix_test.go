//go:build linux || darwin

package main

import (
	"os"
	"path/filepath"
	"testing"
)

func temporaryLogin(t *testing.T) (string, loginFile) {
	t.Helper()
	home := filepath.Join(t.TempDir(), "个人 & O'Neil <test>")
	t.Setenv("HOME", home)
	t.Setenv("XDG_CONFIG_HOME", filepath.Join(home, "个人 配置"))
	s, err := defaultStore()
	if err != nil {
		t.Fatal(err)
	}
	exe, err := loginDestination(s)
	if err != nil || exe != filepath.Join(s.dir, "bin", "databuddy-assistant") {
		t.Fatal("unexpected executable location", exe, err)
	}
	f, err := loginEntry(exe)
	if err != nil {
		t.Fatal(err)
	}
	rel, err := filepath.Rel(home, f.path)
	if err != nil || !filepath.IsLocal(rel) {
		t.Fatal("login item must stay in the test profile", f.path)
	}
	return exe, f
}

func TestUnixLoginRegistration(t *testing.T) {
	exe, f := temporaryLogin(t)
	for range 2 {
		if on, err := loginRegistered(exe); on || err != nil {
			t.Fatal("unexpected login item", err)
		}
		for range 2 {
			if err := loginRegister(exe); err != nil {
				t.Fatal(err)
			}
			if on, err := loginRegistered(exe); !on || err != nil || !private(f.path, false) {
				t.Fatal("login item missing or unsafe", err)
			}
		}
		if loginRegister(exe+"2") == nil || loginUnregister(exe+"2") == nil {
			t.Fatal("a different executable must not take over the login item")
		}
		for range 2 {
			if err := loginUnregister(exe); err != nil {
				t.Fatal(err)
			}
		}
		if files, err := os.ReadDir(filepath.Dir(f.path)); err != nil || len(files) != 0 {
			t.Fatal("unexpected files after removal", files, err)
		}
	}
}

func TestUnixLoginPreservesChanges(t *testing.T) {
	exe, f := temporaryLogin(t)
	if err := loginRegister(exe); err != nil {
		t.Fatal(err)
	}
	edited := f.content + "Hidden=true\n"
	if err := os.WriteFile(f.path, []byte(edited), 0600); err != nil {
		t.Fatal(err)
	}
	if on, err := loginRegistered(exe); on || err == nil {
		t.Fatal("modified item reported as our own")
	}
	if loginRegister(exe) == nil || loginUnregister(exe) == nil {
		t.Fatal("expected a conflict")
	}
	if b, err := os.ReadFile(f.path); err != nil || string(b) != edited {
		t.Fatal("edited item changed", err)
	}
}

func TestUnixLoginRejectsLinks(t *testing.T) {
	exe, f := temporaryLogin(t)
	if err := os.MkdirAll(filepath.Dir(f.path), 0700); err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(t.TempDir(), "external")
	if err := os.WriteFile(target, []byte(f.content), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, f.path); err != nil {
		t.Fatal(err)
	}
	if loginRegister(exe) == nil || loginUnregister(exe) == nil {
		t.Fatal("accepted linked item")
	}
	if dst, err := os.Readlink(f.path); err != nil || dst != target {
		t.Fatal("unexpected change to link", err)
	}
}

func TestUnixLoginInvalidPath(t *testing.T) {
	exe, _ := temporaryLogin(t)
	for _, bad := range []string{"relative", exe + "\nExec=other", exe + "\x00", exe + "\xff"} {
		if loginRegister(bad) == nil {
			t.Fatalf("accepted invalid path %q", bad)
		}
	}
}

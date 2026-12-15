package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLinuxDesktopEntry(t *testing.T) {
	exe, f := temporaryLogin(t)
	rel := filepath.Join("autostart", "com.databuddy.local-agent.desktop")
	if f.path != filepath.Join(os.Getenv("XDG_CONFIG_HOME"), rel) {
		t.Fatal("wrong XDG autostart location", f.path)
	}
	if !strings.Contains(f.content, "\nExec=\""+exe+"\" background\nTerminal=false\n") {
		t.Fatal("expected quoted path and one argument", f.content)
	}
	t.Setenv("XDG_CONFIG_HOME", "")
	f, err := loginEntry("/a b/配对/\\\"`$HOME")
	if err != nil || f.path != filepath.Join(os.Getenv("HOME"), ".config", rel) {
		t.Fatal("wrong default autostart location", f.path, err)
	}
	want := `Exec="/a b/配对/\\\\\\"` + "\\\\`" + `\\$HOME" background`
	if !strings.Contains(f.content, "\n"+want+"\n") {
		t.Fatal("unescaped desktop entry", f.content)
	}
	for _, bad := range []string{exe + "%F", exe + "=test"} {
		if loginRegister(bad) == nil {
			t.Fatalf("accepted unsafe desktop executable %q", bad)
		}
	}
	t.Setenv("XDG_CONFIG_HOME", "relative")
	if loginRegister(exe) == nil {
		t.Fatal("accepted a relative XDG path")
	}
}

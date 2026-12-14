package main

import (
	"bufio"
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"databuddy/local-agent/internal/welink"
)

func TestInteractiveExportSetup(t *testing.T) {
	s := store{dir: filepath.Join(t.TempDir(), "本机 & personal")}
	config, err := prepareExports(s)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(config)
	var data map[string]string
	folder := filepath.Join(s.dir, "exports")
	if err != nil || json.Unmarshal(raw, &data) != nil || len(data) != 1 || data["exportDir"] != folder {
		t.Fatal("expected a single exportDir setting")
	}
	if !private(s.dir, true) || !private(folder, true) || !private(config, false) {
		t.Fatal("setup must keep user files private")
	}
	connector, err := welink.Load(config)
	if err != nil || !slices.Equal(connector.Capabilities(), []string{"LIST", "IMPORT"}) {
		t.Fatal("unexpected connector capabilities", err)
	}
	if retry, err := prepareExports(s); err != nil || retry != config {
		t.Fatal("retry should reuse setup", err)
	}
	custom := `{"exportDir":"/different/path"}`
	if err := os.WriteFile(config, []byte(custom), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := prepareExports(s); err == nil {
		t.Fatal("custom config accepted for automatic pairing")
	}
	if after, err := os.ReadFile(config); err != nil || string(after) != custom {
		t.Fatal("must preserve custom config")
	}
}

func TestInteractiveRefusesLink(t *testing.T) {
	s := store{dir: t.TempDir()}
	if err := os.Symlink(t.TempDir(), filepath.Join(s.dir, "exports")); err != nil {
		t.Skip("symlink not available")
	}
	if _, err := prepareExports(s); err == nil {
		t.Fatal("linked folder accepted")
	}
}

func TestInteractivePrompt(t *testing.T) {
	got, err := readPrompt(t.Context(), bufio.NewReader(strings.NewReader(" A & B \r\n")))
	if err != nil || got != "A & B" {
		t.Fatal("name should be treated as data")
	}
	for _, bad := range []string{"", "one\ntwo\n", strings.Repeat("a", 4096) + "\n"} {
		if _, err := readPrompt(t.Context(), bufio.NewReader(strings.NewReader(bad))); err == nil {
			t.Fatal("accepted missing, multi-line or oversized input")
		}
	}
}

func TestInteractiveApproval(t *testing.T) {
	for _, response := range []string{"\n", "no\n", "y\n", "YES\nmore\n", "YES"} {
		if err := readApproval(t.Context(), bufio.NewReader(strings.NewReader(response))); err == nil {
			t.Fatalf("accepted %q without explicit approval", response)
		}
	}
	for _, response := range []string{"YES\n", "yes\r\n"} {
		if err := readApproval(t.Context(), bufio.NewReader(strings.NewReader(response))); err != nil {
			t.Fatal(err)
		}
	}
}

func TestInteractiveManagedConfig(t *testing.T) {
	s := store{dir: filepath.Join(t.TempDir(), "profile")}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	if separateProfile(store{dir: filepath.Dir(exe)}) {
		t.Fatal("must not use the application directory as the profile")
	}
	// The test executable supplies a native file. Preview never invokes it.
	config, err := json.Marshal(map[string]any{
		"executable": exe, "expectedAccount": "local-test",
		"commands": map[string][]string{
			"IDENTITY": {"who"}, "LIST": {"list"}, "IMPORT": {"import"}, "SEND": {"send"},
		},
		"targets": map[string]string{"review": "private-target"},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(s.dir, 0700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(s.dir, "welink-cli.json")
	if err := os.WriteFile(path, config, 0600); err != nil {
		t.Fatal(err)
	}
	opts, err := initialConfig(s)
	if err != nil || opts.config != path || !opts.interactive || opts.previewDigest == nil {
		t.Fatal("valid managed config not selected", err)
	}
	d := &device{ConfigPath: opts.config, ConfigDigest: *opts.previewDigest}
	if err := showConnector(s, d); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, append(config, '\n'), 0600); err != nil {
		t.Fatal(err)
	}
	opts.name = "test"
	if err := s.pair(t.Context(), opts); err != errChanged {
		t.Fatal("pair must reject configuration drift", err)
	}
	if err := showConnector(s, d); err != errChanged {
		t.Fatal("approval must reject configuration drift", err)
	}
	if err := os.WriteFile(path, []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := initialConfig(s); err == nil {
		t.Fatal("invalid managed config must stop setup")
	}
	if _, err := os.Lstat(filepath.Join(s.dir, "exports")); !os.IsNotExist(err) {
		t.Fatal("unexpected switch to export mode")
	}
}

func TestInteractiveUsesOnlyBoundConfig(t *testing.T) {
	bundle := t.TempDir()
	t.Chdir(bundle)
	if err := os.WriteFile("welink-cli.json", []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}
	s := store{dir: filepath.Join(t.TempDir(), "profile")}
	opts, err := initialConfig(s)
	if err != nil || opts.config != filepath.Join(s.dir, "welink.json") || opts.previewDigest == nil {
		t.Fatal("current working directory must not influence setup", err)
	}
	d := &device{ConfigPath: opts.config, ConfigDigest: *opts.previewDigest}
	if err := os.WriteFile(filepath.Join(s.dir, "welink-cli.json"), []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := showConnector(s, d); err != nil {
		t.Fatal("a later CLI config must not change an existing pairing", err)
	}
}

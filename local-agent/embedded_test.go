package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestOfflineRuntimePinnedAndIsolated(t *testing.T) {
	old, prev := embeddedManifest, browserSHA256
	defer func() { embeddedManifest, browserSHA256 = old, prev }()
	dir := t.TempDir()
	manifest := map[string]string{}
	for _, name := range []string{"runtime.pyz", "python/python.exe", "chromium/chrome.exe", "python/python313._pth"} {
		path := filepath.Join(dir, name)
		if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, []byte(name), 0600); err != nil {
			t.Fatal(err)
		}
		manifest[name] = fmt.Sprintf("%x", sha256.Sum256([]byte(name)))
	}
	data, _ := json.Marshal(manifest)
	embeddedManifest = fmt.Sprintf("%x", sha256.Sum256(data))
	browserSHA256 = manifest["runtime.pyz"]
	pin := filepath.Join(dir, "runtime.json")
	if err := os.WriteFile(pin, data, 0600); err != nil {
		t.Fatal(err)
	}
	python, archive, err := embeddedRuntime(dir)
	if err != nil || python != filepath.Join(dir, "python", "python.exe") || archive != filepath.Join(dir, "runtime.pyz") {
		t.Fatal("invalid bundled paths")
	}
	t.Setenv("BROWSER_EXECUTABLE_PATH", "unexpected-program")
	t.Setenv("PLAYWRIGHT_BROWSERS_PATH", "unexpected-program")
	if strings.Contains(strings.Join(browserEnv(), "\n"), "unexpected-program") {
		t.Fatal("external browser override")
	}
	if err := os.WriteFile(filepath.Join(dir, "chromium", "chrome.exe"), []byte("replacement"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := embeddedRuntime(dir); err == nil {
		t.Fatal("replacement browser accepted")
	}
	if err := os.WriteFile(pin, []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := embeddedRuntime(dir); err == nil {
		t.Fatal("replacement manifest accepted")
	}
}

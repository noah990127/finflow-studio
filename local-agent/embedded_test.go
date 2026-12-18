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
	defer func() { systemChrome = "" }()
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
	t.Setenv("DATABUDDY_SYSTEM_CHROME", "1")
	if strings.Contains(strings.Join(browserEnv(), "\n"), "DATABUDDY_SYSTEM_CHROME") {
		t.Fatal("environment selected Lite in a full build")
	}
	systemChrome = "1"
	if _, _, err := embeddedRuntime(dir); err == nil {
		t.Fatal("Lite accepted a full manifest")
	}
	delete(manifest, "chromium/chrome.exe")
	data, _ = json.Marshal(manifest)
	embeddedManifest = fmt.Sprintf("%x", sha256.Sum256(data))
	if err := os.WriteFile(pin, data, 0600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := embeddedRuntime(dir); err != nil {
		t.Fatal(err)
	}
	env := strings.Join(browserEnv(), "\n")
	if !strings.Contains(env, "DATABUDDY_SYSTEM_CHROME=1") || strings.Contains(env, "unexpected-program") {
		t.Fatal("Lite browser environment")
	}
	systemChrome = ""
	if _, _, err := embeddedRuntime(dir); err == nil {
		t.Fatal("full accepted a Lite manifest")
	}
	if err := os.WriteFile(pin, []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := embeddedRuntime(dir); err == nil {
		t.Fatal("replacement manifest accepted")
	}
}

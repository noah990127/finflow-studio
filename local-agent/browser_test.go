package main

import (
	"crypto/sha256"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestBrowserCredentialAndRuntime(t *testing.T) {
	d := device{Secret: strings.Repeat("a", 43)}
	if key := d.browserKey(); key == d.Secret || len(key) != 43 || key != d.browserKey() {
		t.Fatal("wrong browser credential")
	}
	t.Setenv("BROWSER_AGENT_TOKEN", "never-inherit")
	t.Setenv("WELINK_TOKEN", "never-inherit")
	t.Setenv("PYTHONPATH", "never-inherit")
	if strings.Contains(strings.Join(browserEnv(""), "\n"), "never-inherit") {
		t.Fatal("unsafe environment")
	}
	old := browserSHA256
	t.Cleanup(func() { browserSHA256 = old })
	browserSHA256 = fmt.Sprintf("%x", sha256.Sum256([]byte("runtime")))
	s := store{dir: filepath.Join(t.TempDir(), "profile")}
	dir := filepath.Join(s.dir, "browser", browserSHA256)
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	py := filepath.Join(dir, "python")
	file := filepath.Join(dir, "runtime.pyz")
	if err := os.WriteFile(filepath.Join(dir, "python.path"), []byte(py), 0600); err != nil {
		t.Fatal(err)
	}
	for _, data := range []string{"runtime", "replacement"} {
		if err := os.WriteFile(file, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
		path, name, err := s.browserRuntime()
		if data == "runtime" && (err != nil || path != py || name != file) {
			t.Fatal("valid installation refused")
		}
		if data != "runtime" && err == nil {
			t.Fatal("modified archive accepted")
		}
	}
}

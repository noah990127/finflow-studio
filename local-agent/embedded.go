package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
)

// Use the same immutable, user-local installation for the console and the
// separately copied login helper. Never consult PATH or browser/python.path.
func embeddedRuntime(base string) (string, string, error) {
	data, err := readLimited(filepath.Join(base, "runtime.json"), 64<<10)
	digest := sha256.Sum256(data)
	var files map[string]string
	if err != nil || embeddedManifest != hex.EncodeToString(digest[:]) ||
		json.Unmarshal(data, &files) != nil || files["runtime.pyz"] != browserSHA256 ||
		files["python/python.exe"] == "" || files["chromium/chrome.exe"] == "" {
		return "", "", errBrowser
	}
	for name, want := range files {
		if !filepath.IsLocal(name) || !matchesFile(filepath.Join(base, filepath.FromSlash(name)), want) {
			return "", "", errBrowser
		}
	}
	return filepath.Join(base, "python", "python.exe"), filepath.Join(base, "runtime.pyz"), nil
}

func matchesFile(path, want string) bool {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > 512<<20 {
		return false
	}
	f, err := os.Open(path)
	if err != nil {
		return false
	}
	defer f.Close()
	h := sha256.New()
	n, err := io.Copy(h, io.LimitReader(f, info.Size()+1))
	return err == nil && n == info.Size() && hex.EncodeToString(h.Sum(nil)) == want
}

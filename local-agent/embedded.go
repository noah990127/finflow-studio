package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// Set at link time only for the Windows Lite installer.
var systemChrome string

// Use the same immutable, user-local installation for the console and the
// separately copied login helper. Never consult PATH or browser/python.path.
func embeddedRuntime(base string) (string, string, error) {
	data, err := readLimited(filepath.Join(base, "runtime.json"), 64<<10)
	digest := sha256.Sum256(data)
	var files map[string]string
	if err != nil || embeddedManifest != hex.EncodeToString(digest[:]) ||
		json.Unmarshal(data, &files) != nil || files["runtime.pyz"] != browserSHA256 ||
		files["python/python.exe"] == "" || (files["chromium/chrome.exe"] == "") != (systemChrome == "1") {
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

// Upgrade the already approved helper offline. Preserve disabled startup,
// device secret and permissions. A failed state write can be safely retried
// because installCopy accepts the exact new helper as well as the old one.
func (s store) refreshEmbedded(ctx context.Context) error {
	if embeddedManifest == "" {
		return errInstallation
	}
	if enterpriseDigest != "" {
		if _, err := enterprise(); err != nil {
			return err
		}
	}
	lock, err := s.stopAndLock(ctx)
	if err != nil {
		return err
	}
	defer lock.Close()
	d, err := s.load()
	if err == errNotPaired {
		return nil
	}
	if err != nil {
		return err
	}
	if studioOrigin != "" && strings.TrimSuffix(d.Server, "/") != studioOrigin {
		return errors.New("此设备已绑定其他工作台，请先核对旧地址")
	}
	if d.Enterprise {
		if err := checkSavedConnector(d); err != nil {
			return err
		}
		p, err := enterprise()
		if err != nil {
			return err
		}
		d.CA, err = p.ca()
		if err != nil {
			return err
		}
		if _, err := newAPI(d, false); err != nil {
			return err
		}
		if !d.AutoStart {
			return s.save(d)
		}
	}
	if !d.Unified || !d.Approved || !d.AutoStart {
		return nil
	}
	dest, err := loginDestination(s)
	if err != nil {
		return err
	}
	source, err := loginSource()
	if err != nil {
		return err
	}
	digest, err := installCopy(source, dest, d.LoginDigest)
	if err != nil {
		return err
	}
	d.LoginDigest = digest
	return s.save(d)
}

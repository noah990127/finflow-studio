package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
)

const maxHelperSize = 96 << 20

var errInstallation = errors.New("无法核验个人目录下的助手，请检查目录权限及安装包完整性")

func fileDigest(path string) (string, error) {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() < 1 || info.Size() > maxHelperSize {
		return "", errInstallation
	}
	f, err := os.Open(path)
	if err != nil {
		return "", errInstallation
	}
	defer f.Close()
	actual, err := f.Stat()
	if err != nil || !os.SameFile(info, actual) {
		return "", errInstallation
	}
	h := sha256.New()
	if n, err := io.Copy(h, io.LimitReader(f, maxHelperSize+1)); err != nil || n != info.Size() {
		return "", errInstallation
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// A user may delete the downloaded ZIP after setup. Only the signed-off executable
// is copied. Configuration, consent and grant credentials stay in the private profile.
func installCopy(source, dest, owned string) (string, error) {
	digest, err := fileDigest(source)
	if err != nil || !verifyLoginDigest(digest) {
		return "", errInstallation
	}
	dir := filepath.Dir(dest)
	if !filepath.IsAbs(dest) || os.MkdirAll(dir, 0700) != nil || !private(dir, true) {
		return "", errInstallation
	}
	if _, err := os.Lstat(dest); !os.IsNotExist(err) {
		old, err := fileDigest(dest)
		if err != nil || !private(dest, false) {
			return "", errInstallation
		}
		if old == digest {
			return digest, nil
		}
		if old != owned {
			return "", errors.New("安装位置已有其他文件，未覆盖。请核对个人目录")
		}
	}
	src, err := os.Open(source)
	if err != nil {
		return "", errInstallation
	}
	defer src.Close()
	tmp, err := os.CreateTemp(dir, ".databuddy-install-*")
	if err != nil {
		return "", errInstallation
	}
	path := tmp.Name()
	defer os.Remove(path)
	n, err := io.Copy(tmp, io.LimitReader(src, maxHelperSize+1))
	if err == nil && n <= maxHelperSize {
		err = tmp.Chmod(0700)
	}
	if err == nil {
		err = tmp.Sync()
	}
	if tmp.Close() != nil || err != nil || n > maxHelperSize {
		return "", errInstallation
	}
	if check, err := fileDigest(path); err != nil || check != digest {
		return "", errInstallation
	}
	if err := replaceHelper(path, dest); err != nil {
		if errors.Is(err, errFilesBusy) {
			return "", errFilesBusy
		}
		return "", errInstallation
	}
	return digest, nil
}

func installed(d *device, path string) bool {
	if d.LoginDigest == "" || !private(filepath.Dir(path), true) || !private(path, false) {
		return false
	}
	sum, err := fileDigest(path)
	return err == nil && sum == d.LoginDigest
}

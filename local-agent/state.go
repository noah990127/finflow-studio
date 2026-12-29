package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"
)

var (
	errState     = errors.New("无法安全读写设备文件，请检查用户权限和磁盘空间")
	errLocked    = errors.New("此设备正在使用中，请先停止代理")
	errNotPaired = errors.New("本机尚未配对")
	errChanged   = errors.New("本机配置已更改，请在网页撤销设备后重新配对")
)

// Never persist a job input, meeting result or the one-time code. Pending
// contains only SEND metadata so a crash cannot trigger a second invocation.
type device struct {
	ID           string   `json:"deviceId"`
	Secret       string   `json:"secret"`
	Actor        string   `json:"actor"`
	TenantName   string   `json:"tenantName"`
	Enterprise   bool     `json:"enterprise,omitempty"`
	Unified      bool     `json:"unified,omitempty"`
	Approved     bool     `json:"approved"`
	AutoStart    bool     `json:"autoStart,omitempty"`
	LoginDigest  string   `json:"loginDigest,omitempty"`
	LoginIssue   string   `json:"loginIssue,omitempty"`
	Server       string   `json:"server"`
	CA           []byte   `json:"ca,omitempty"`
	ConfigPath   string   `json:"configPath"`
	ConfigDigest [32]byte `json:"configDigest"`
	LastSend     string   `json:"lastSend,omitempty"`
	Pending      *receipt `json:"pending,omitempty"`
}

func (d *device) fingerprint() string {
	sum := sha256.Sum256([]byte(d.Secret))
	return fmt.Sprintf("%X", sum[:6])
}

func (d *device) authorization() string { return "Bearer " + d.ID + "." + d.Secret }

func displayable(s string) bool {
	return strings.TrimSpace(s) != "" && utf8.RuneCountInString(s) <= 256 &&
		strings.IndexFunc(s, func(r rune) bool { return !unicode.IsPrint(r) || r == utf8.RuneError }) == -1
}

func (d *device) showOwner() {
	fmt.Printf("设备指纹 %s\n工作台账号 %q\n所属组织 %q\n", d.fingerprint(), d.Actor, d.TenantName)
}

type store struct{ dir string }

func (s store) path() string { return filepath.Join(s.dir, "device.dat") }

func (s store) lock() (*os.File, error) {
	if os.MkdirAll(s.dir, 0700) != nil || !private(s.dir, true) {
		return nil, errState
	}
	f, err := os.OpenFile(filepath.Join(s.dir, "device.lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, errState
	}
	if tryLock(f) != nil {
		f.Close()
		return nil, errLocked
	}
	// Acquiring this lock proves any old background marker is stale.
	if err := os.Remove(s.marker()); err != nil && !os.IsNotExist(err) {
		f.Close()
		return nil, errState
	}
	// A power loss between write and rename may leave a private scratch file.
	if err := os.Remove(s.path() + ".tmp"); err != nil && !os.IsNotExist(err) {
		f.Close()
		return nil, errState
	}
	// The optional deduplication ledger must never block device recovery.
	_ = os.Remove(s.notificationPath() + ".tmp")
	return f, nil
}

func (s store) clearPairing() error {
	// Always clear the credential even if the optional ledger is damaged.
	if err := os.Remove(s.path()); err != nil && !os.IsNotExist(err) {
		return errState
	}
	return s.forgetNotifications()
}

func (s store) load() (*device, error) {
	if _, err := os.Lstat(s.path()); os.IsNotExist(err) {
		return nil, errNotPaired
	}
	if !private(s.dir, true) || !private(s.path(), false) {
		return nil, errState
	}
	data, err := readLimited(s.path(), 2<<20)
	if err != nil {
		return nil, errState
	}
	data, err = unprotect(data)
	var d device
	if err != nil || json.Unmarshal(data, &d) != nil || !uuid.MatchString(d.ID) ||
		!filepath.IsAbs(d.ConfigPath) || !displayable(d.Actor) || !displayable(d.TenantName) {
		return nil, errState
	}
	secret, err := base64.RawURLEncoding.Strict().DecodeString(d.Secret)
	if err != nil || len(secret) != 32 || len(d.Secret) != 43 {
		return nil, errState
	}
	if d.Pending != nil && (!uuid.MatchString(d.Pending.ID) || !uuid.MatchString(d.Pending.Lease)) {
		return nil, errState
	}
	return &d, nil
}

func (s store) save(d *device) error {
	data, err := json.Marshal(d)
	if err != nil {
		return errState
	}
	return writePrivate(s.path(), data)
}

func writePrivate(path string, data []byte) error {
	data, err := protect(data)
	if err != nil {
		return errState
	}
	temp := path + ".tmp"
	f, err := os.OpenFile(temp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return errState
	}
	defer os.Remove(temp)
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	if f.Close() != nil || err != nil || replace(temp, path) != nil {
		return errState
	}
	return nil
}

func readLimited(path string, n int64) ([]byte, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	b, err := io.ReadAll(io.LimitReader(f, n+1))
	if err != nil || int64(len(b)) > n {
		return nil, errState
	}
	return b, nil
}

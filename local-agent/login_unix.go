//go:build linux || darwin

package main

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"unicode"
	"unicode/utf8"
)

const loginLabel = "com.databuddy.local-agent"

var (
	errLoginFile     = errors.New("无法读写本人的登录启动项，请检查路径和目录权限")
	errLoginConflict = errors.New("登录启动项已被更改或停用，未覆盖或删除。请在系统登录项设置中检查")
)

func desktopConsent(string) bool            { return false }
func confirmOpen() bool                     { return false }
func confirmDesktop(*device, bool) bool     { return false }
func connectionFailure(string)              {}
func chooseStartup(*device) (string, error) { return "", errInstallation }

func loginSource() (string, error) {
	path, err := os.Executable()
	if err != nil {
		return "", err
	}
	return filepath.EvalSymlinks(path)
}

func validLoginPath(path string) bool {
	return filepath.IsAbs(path) && utf8.ValidString(path) && strings.IndexFunc(path, unicode.IsControl) < 0
}

func loginDestination(s store) (string, error) {
	if !validLoginPath(s.dir) {
		return "", errLoginFile
	}
	return filepath.Join(s.dir, "bin", "databuddy-assistant"), nil
}

// Used for the first session only. Subsequent sessions use the desktop's
// regular login item. Nil standard streams connect the child to /dev/null.
func launchBackground(exe string) error {
	if !validLoginPath(exe) {
		return errLoginFile
	}
	cmd := exec.Command(exe, "background")
	cmd.Dir = filepath.Dir(exe)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if err := cmd.Start(); err != nil {
		return err
	}
	return cmd.Process.Release()
}

type loginFile struct {
	path, content string
}

// A desktop setting may add Hidden=true or Disabled to our file. Treat any
// edit as a conflict, including during removal, so we never undo that choice.
func (f loginFile) registered() (bool, error) {
	dir, err := os.Lstat(filepath.Dir(f.path))
	if os.IsNotExist(err) {
		return false, nil
	}
	if err != nil || !dir.IsDir() || dir.Mode().Perm()&0022 != 0 {
		return false, errLoginFile
	}
	stat, ok := dir.Sys().(*syscall.Stat_t)
	if !ok || int(stat.Uid) != os.Geteuid() {
		return false, errLoginFile
	}
	if _, err := os.Lstat(f.path); os.IsNotExist(err) {
		return false, nil
	}
	if !private(f.path, false) {
		return false, errLoginConflict
	}
	// Accept only the exact former display names when migrating the Linux
	// entry. The executable, arguments and disabled/hidden policy stay pinned.
	legacy := strings.ReplaceAll(f.content, "Name=Databuddy Desktop Assistant", "Name=Databuddy WeLink Desktop Assistant")
	legacy = strings.ReplaceAll(legacy, "Name[zh_CN]=Databuddy 桌面助手", "Name[zh_CN]=Databuddy WeLink 桌面助手")
	b, err := readLimited(f.path, int64(len(legacy)))
	if err != nil || (string(b) != f.content && string(b) != legacy) {
		return false, errLoginConflict
	}
	return true, nil
}

func loginRegistered(exe string) (bool, error) {
	f, err := loginEntry(exe)
	if err != nil {
		return false, err
	}
	return f.registered()
}

func loginRegister(exe string) error {
	f, err := loginEntry(exe)
	if err != nil {
		return err
	}
	dir := filepath.Dir(f.path)
	if os.MkdirAll(dir, 0700) != nil {
		return errLoginFile
	}
	if exists, err := f.registered(); err != nil || exists {
		return err
	}
	// Publish only a complete entry. Link cannot overwrite another file if
	// one appeared between checking and installing the login item.
	tmp, err := os.CreateTemp(dir, ".databuddy-*")
	if err != nil {
		return errLoginFile
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.WriteString(f.content)
	if tmp.Close() != nil || err != nil || os.Link(tmp.Name(), f.path) != nil {
		return errLoginFile
	}
	return nil
}

func loginUnregister(exe string) error {
	f, err := loginEntry(exe)
	if err != nil {
		return err
	}
	if exists, err := f.registered(); err != nil || !exists {
		return err
	}
	if err := os.Remove(f.path); err != nil && !os.IsNotExist(err) {
		return errLoginFile
	}
	return nil
}

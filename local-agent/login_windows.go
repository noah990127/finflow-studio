package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

const (
	helperName  = "Databuddy-Assistant.exe"
	startupName = "Databuddy Assistant"
	runKey      = `Software\Microsoft\Windows\CurrentVersion\Run`
)

// Set only in the console executable by package-teamops-device.py.
var helperSHA256 string

func confirmOpen() bool {
	return desktopConsent("允许从浏览器打开本机助手并连接 " + studioOrigin + " 吗？")
}

func confirmDesktop(d *device, renew bool) bool {
	if !discoverable(d) {
		return false
	}
	prompt := "请核对网页上的工号和设备指纹。"
	if renew {
		prompt = "工作台已拒绝原配对。请核对工号和新指纹，同意后用本次配对替换失效记录，原权限不继承。"
	}
	message := fmt.Sprintf("工作台  %s\n工号  %s\n设备指纹  %s\n\n%s是否连接这台电脑，并在登录 Windows 时自动启动？\n\n只启用你在网页上确认的权限，个人和团队共用。更新安装前会另行确认。", d.Server, d.Actor, d.fingerprint(), prompt)
	return desktopConsent(message)
}

func connectionFailure(message string) {
	title, _ := windows.UTF16PtrFromString("Databuddy 桌面助手")
	if body, err := windows.UTF16PtrFromString(message); err == nil {
		windows.MessageBox(0, body, title, windows.MB_OK|windows.MB_ICONWARNING|windows.MB_SETFOREGROUND)
	}
}

// For an existing profile that has not enabled auto-start. A No response
// never grants access by itself.
func chooseStartup(d *device) (string, error) {
	if !discoverable(d) {
		return "", errInstallation
	}
	title, _ := windows.UTF16PtrFromString("连接 Databuddy 桌面助手")
	body, err := windows.UTF16PtrFromString(fmt.Sprintf("工作台  %s\n工号  %s\n设备指纹  %s\n\n请核对网页上的工号和设备指纹。是否连接并在登录 Windows 时自动启动？更新安装前会另行确认。\n\n是 · 连接并开启登录自启\n否 · 选择是否仅本次连接\n取消 · 不连接", d.Server, d.Actor, d.fingerprint()))
	if err != nil {
		return "", errInstallation
	}
	answer, err := windows.MessageBox(0, body, title, windows.MB_YESNOCANCEL|windows.MB_DEFBUTTON3|windows.MB_ICONQUESTION|windows.MB_SETFOREGROUND)
	if err == nil && answer == 6 {
		return "YES", nil
	}
	if err == nil && answer == 7 && desktopConsent("仅本次连接这台电脑吗？关闭助手窗口后会停止连接，不开启登录自启。") {
		return "ONCE", nil
	}
	return "", errDeclined
}

func desktopConsent(message string) bool {
	title, _ := windows.UTF16PtrFromString("连接 Databuddy 桌面助手")
	body, err := windows.UTF16PtrFromString(message)
	if err != nil {
		return false
	}
	answer, err := windows.MessageBox(0, body, title, windows.MB_YESNO|windows.MB_DEFBUTTON2|windows.MB_ICONQUESTION|windows.MB_SETFOREGROUND)
	return err == nil && answer == 6 // IDYES
}

func verifyLoginDigest(digest string) bool {
	return len(digest) == sha256.Size*2 && digest == helperSHA256
}

func loginSource() (string, error) {
	self, err := os.Executable()
	if err != nil || !filepath.IsAbs(self) {
		return "", errState
	}
	path := filepath.Join(filepath.Dir(self), helperName)
	digest, err := fileDigest(path)
	if err != nil || !verifyLoginDigest(digest) {
		return "", errors.New("无法验证 Databuddy-Assistant.exe，请核对安装包并重新完整解压")
	}
	return path, nil
}

func loginDestination(_ store) (string, error) {
	base, err := windows.KnownFolderPath(windows.FOLDERID_LocalAppData, 0)
	if err != nil || !filepath.IsAbs(base) || len(filepath.VolumeName(base)) != 2 {
		return "", errState
	}
	return filepath.Join(base, "Databuddy", "Assistant", helperName), nil
}

func loginCommand(exe string) (string, error) {
	dest, err := loginDestination(store{})
	if err != nil || exe != dest || strings.ContainsRune(exe, '"') {
		return "", errState
	}
	command := `"` + exe + `" background`
	// Windows limits a Run value to 260 characters.
	if line, err := windows.UTF16FromString(command); err != nil || len(line) > windows.MAX_PATH {
		return "", errors.New("当前用户目录路径过长，无法设置登录启动")
	}
	return command, nil
}

type startupKey interface {
	GetValue(string, []byte) (int, uint32, error)
	SetStringValue(string, string) error
	DeleteValue(string) error
}

func startupRegistered(key startupKey, command string) (bool, error) {
	// Compare the entire bounded REG_SZ, including its terminator. A string
	// lookup would silently ignore any bytes after the first NUL.
	line, err := windows.UTF16FromString(command)
	if err != nil {
		return false, err
	}
	want, err := binary.Append(nil, binary.LittleEndian, line)
	if err != nil {
		return false, err
	}
	value := make([]byte, len(want))
	n, kind, err := key.GetValue(startupName, value)
	if errors.Is(err, registry.ErrNotExist) {
		return false, nil
	}
	if err != nil && !errors.Is(err, registry.ErrShortBuffer) {
		return false, err
	}
	if err != nil || kind != registry.SZ || n != len(want) || !bytes.Equal(value, want) {
		return false, errors.New("发现同名的其他 Windows 启动项，未更改，请联系管理员")
	}
	return true, nil
}

// Only report our registration. Windows controls whether a registered app
// runs at sign-in. Never change the user's separate Startup Apps switch.
func loginRegistered(exe string) (bool, error) {
	command, err := loginCommand(exe)
	if err != nil {
		return false, err
	}
	key, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.QUERY_VALUE)
	if errors.Is(err, registry.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	defer key.Close()
	return startupRegistered(key, command)
}

func loginRegister(exe string) error   { return changeLogin(exe, true) }
func loginUnregister(exe string) error { return changeLogin(exe, false) }

func changeLogin(exe string, enable bool) error {
	command, err := loginCommand(exe)
	if err != nil {
		return err
	}
	const access = registry.QUERY_VALUE | registry.SET_VALUE
	var key registry.Key
	if enable {
		key, _, err = registry.CreateKey(registry.CURRENT_USER, runKey, access)
	} else {
		key, err = registry.OpenKey(registry.CURRENT_USER, runKey, access)
		if errors.Is(err, registry.ErrNotExist) {
			return nil
		}
	}
	if err != nil {
		return err
	}
	defer key.Close()
	return changeStartupEntry(key, command, enable)
}

func changeStartupEntry(key startupKey, command string, enable bool) error {
	present, err := startupRegistered(key, command)
	if err != nil || present == enable {
		return err
	}
	if enable {
		return key.SetStringValue(startupName, command)
	}
	return key.DeleteValue(startupName)
}

func launchBackground(exe string) error {
	p, err := startLoginProcess(exe)
	if err != nil {
		return err
	}
	return p.Release()
}

func startLoginProcess(exe string) (*os.Process, error) {
	if _, err := loginCommand(exe); err != nil {
		return nil, err
	}
	cmd := exec.Command(exe, "background")
	cmd.Dir = filepath.Dir(exe)
	if err := cmd.Start(); err != nil {
		return nil, errors.New("无法启动 Databuddy 桌面助手，请检查安装和系统设置")
	}
	return cmd.Process, nil
}

func removeHelper(path string) error {
	return changeHelperFile(path, func() error { return os.Remove(path) })
}

func replaceHelper(tmp, dest string) error {
	return changeHelperFile(dest, func() error { return replace(tmp, dest) })
}

func sharingViolation(err error) bool {
	return errors.Is(err, windows.ERROR_ACCESS_DENIED) || errors.Is(err, windows.ERROR_SHARING_VIOLATION) ||
		errors.Is(err, windows.ERROR_LOCK_VIOLATION) || errors.Is(err, windows.ERROR_BUSY)
}

// Never retry replacing a different file which arrived during a wait.
func changeHelperFile(path string, change func() error) error {
	before, statErr := os.Lstat(path)
	if os.IsNotExist(statErr) {
		return change()
	}
	if statErr != nil || !before.Mode().IsRegular() {
		return errInstallation
	}
	return retrySharing(func() error {
		current, err := os.Lstat(path)
		if err != nil || !current.Mode().IsRegular() || current.Size() != before.Size() ||
			!current.ModTime().Equal(before.ModTime()) || !os.SameFile(before, current) {
			return errInstallation
		}
		return change()
	}, sharingViolation, 12*time.Second)
}

func setupFileCode(err error) int {
	switch {
	case errors.Is(err, windows.ERROR_DISK_FULL), errors.Is(err, windows.ERROR_HANDLE_DISK_FULL):
		return 29
	case errors.Is(err, windows.ERROR_ACCESS_DENIED), errors.Is(err, windows.ERROR_WRITE_PROTECT):
		return 28
	}
	return 0
}

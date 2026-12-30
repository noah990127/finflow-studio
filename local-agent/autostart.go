package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"

	"golang.org/x/term"
)

var errNoConsent = errors.New("尚未开启登录自启，请运行 local-agent start 确认")
var errNoLaunch = errors.New("未能确认后台助手启动。请检查系统登录项和 local-agent status，需要时用 local-agent run 在前台运行")

// Probe the device grant without leasing work, even when a user approves
// on the web before finishing local setup.
func (a *API) awaitGrant(parent context.Context) error {
	ctx, cancel := context.WithTimeout(parent, 5*time.Minute)
	defer cancel()
	fmt.Println("等待网页确认配对。若已在网页选择权限，请保持网页打开，助手会自动继续。")
	for ctx.Err() == nil {
		var reply struct{ State string }
		err := a.post(ctx, "/status", struct{}{}, &reply)
		if err != nil && !errors.Is(err, errRetry) {
			return err
		}
		if err == nil {
			switch reply.State {
			case "ACTIVE":
				return ctx.Err()
			case "PENDING":
			default:
				return errProtocol
			}
		}
		wait(ctx, 1500*time.Millisecond, nil)
	}
	if parent.Err() != nil {
		return parent.Err()
	}
	return errors.New("未收到工作台确认，未开启自启。请打开工作台的「桌面助手」重新连接，无需重装")
}

func (a *API) stopped() {
	ctx, cancel := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel()
	_ = a.post(ctx, "/status", map[string]string{"mode": "STOPPED"}, &struct{}{})
}

func (s store) marker() string { return filepath.Join(s.dir, "login.running") }

// The lock, not the diagnostic PID, is authoritative. A marker left after a
// power loss cannot make a stopped worker appear live.
func (s store) running() bool {
	if !private(s.dir, true) || !private(s.marker(), false) {
		return false
	}
	f, err := s.lock()
	if err == nil {
		f.Close()
	}
	return errors.Is(err, errLocked)
}

func (s store) stopAndLock(ctx context.Context) (*os.File, error) {
	lock, err := s.lock()
	if !errors.Is(err, errLocked) || !private(s.marker(), false) {
		return lock, err
	}
	// Only request cooperative cancellation. Never send a signal to a PID
	// supplied by a file and never interrupt a foreground command.
	if err := os.Remove(s.marker()); err != nil && !os.IsNotExist(err) {
		return nil, errState
	}
	until := time.Now().Add(8 * time.Second)
	for time.Now().Before(until) && ctx.Err() == nil {
		wait(ctx, 100*time.Millisecond, nil)
		lock, err = s.lock()
		if !errors.Is(err, errLocked) {
			return lock, err
		}
	}
	return nil, errLocked
}

func (s store) manage(ctx context.Context, op string) error {
	stop := op == "pause" || op == "disable" || op == "forget"
	var lock *os.File
	var err error
	if stop {
		lock, err = s.stopAndLock(ctx)
	} else {
		lock, err = s.lock()
	}
	if errors.Is(err, errLocked) && !stop {
		if op == "background" {
			return nil
		}
		if s.running() {
			fmt.Println("助手已在后台运行，无需重复启动。")
			return nil
		}
	}
	if err != nil {
		return err
	}
	defer func() {
		if lock != nil {
			lock.Close()
		}
	}()
	if op == "pause" {
		fmt.Println("后台助手已暂停。下次登录电脑时按自启设置启动。")
		return nil
	}
	d, err := s.load()
	if op == "forget" || op == "disable" {
		if err != nil && op != "forget" {
			return err
		}
		return s.removeLogin(d, op == "forget")
	}
	if err != nil {
		return err
	}
	exe, err := loginDestination(s)
	if err != nil {
		return err
	}
	if op == "background" {
		return s.background(ctx, d, exe)
	}
	if op == "start" && d.Enterprise && d.Unified && d.Approved && d.AutoStart {
		op = "resume"
	}
	if op == "start" || op == "enable" {
		d.showOwner()
		if err := showConnector(s, d); err != nil {
			return err
		}
	} else if op == "resume" && d.AutoStart && d.Pending == nil {
		if err := checkSavedConnector(d); err != nil {
			return err
		}
	}
	if op == "start" && !d.AutoStart {
		var answer string
		if d.Enterprise && d.Unified && releasePattern.MatchString(updateStamp) {
			answer, err = chooseStartup(d)
		} else {
			if !term.IsTerminal(int(os.Stdin.Fd())) {
				return errors.New("请在终端中确认配对")
			}
			fmt.Println("请核对网页上的账号、设备指纹和权限。")
			fmt.Println("同意后将安装到个人目录，登录电脑时自动在后台连接。可在助手设置中暂停或关闭自启。")
			if updateStamp != "" {
				fmt.Println("企业助手只自动检查更新。确认更新后才会停止本机任务、安装并重启。")
			}
			fmt.Print("同意并开启登录自启请输入 YES，仅在本窗口运行请输入 ONCE，其他输入退出：")
			answer, err = readPrompt(ctx, bufio.NewReader(os.Stdin))
		}
		if err != nil {
			return err
		}
		switch strings.ToUpper(answer) {
		case "YES":
			op = "enable"
		case "ONCE":
			fmt.Println("仅本次运行，请保持窗口打开，按 Ctrl+C 停止。")
			return s.foreground(ctx, d, false)
		default:
			return errors.New("未授权连接，未开启自启。请在网页核对设备授权")
		}
	} else if !d.Approved {
		return errNoConsent
	}
	if op == "enable" {
		if err := s.enable(ctx, d, exe); err != nil {
			return err
		}
	}
	if err := checkLogin(d, exe); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	lock.Close()
	lock = nil
	if err := launchBackground(exe); err != nil {
		return errNoLaunch
	}
	for until := time.Now().Add(6 * time.Second); ctx.Err() == nil && time.Now().Before(until); {
		wait(ctx, 100*time.Millisecond, nil)
		if s.running() {
			fmt.Println("助手已在后台运行，可以关闭此窗口。以后登录电脑将自动启动。")
			return nil
		}
	}
	return errNoLaunch
}

func checkLogin(d *device, exe string) error {
	if !d.AutoStart || !d.Approved {
		return errNoConsent
	}
	ok, err := loginRegistered(exe)
	if err != nil {
		return err
	}
	if !ok {
		return errors.New("系统登录项已移除。可在助手设置中重新开启登录自启")
	}
	if !installed(d, exe) {
		return errInstallation
	}
	return nil
}

func checkSavedConnector(d *device) error {
	c, err := d.connector()
	if err != nil || c.ConfigDigest() != d.ConfigDigest {
		return errChanged
	}
	return nil
}

func (s store) enable(ctx context.Context, d *device, exe string) error {
	api, err := newAPI(d, false)
	if err != nil {
		return err
	}
	defer api.client.CloseIdleConnections()
	if err := api.awaitGrant(ctx); err != nil {
		return err
	}
	if err := checkSavedConnector(d); err != nil {
		return err
	}
	registered, err := loginRegistered(exe)
	if err != nil {
		return err
	}
	source, err := loginSource()
	if err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	_, before := os.Lstat(exe)
	digest, err := installCopy(source, exe, d.LoginDigest)
	if err != nil {
		return err
	}
	// Remove a newly installed copy if the user interrupts setup or the
	// OS refuses registration. Never remove a pre-existing file.
	committed := false
	if os.IsNotExist(before) {
		defer func() {
			if !committed && installed(&device{LoginDigest: digest}, exe) {
				_ = removeHelper(exe)
			}
		}()
	}
	// The OS entry alone grants nothing. No other process can enter the
	// worker until the protected state is committed and this lock is released.
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := loginRegister(exe); err != nil {
		return fmt.Errorf("无法设置登录自启，可使用 local-agent run：%w", err)
	}
	updated := *d
	updated.Approved, updated.AutoStart, updated.LoginDigest, updated.LoginIssue = true, true, digest, ""
	if err := s.save(&updated); err != nil {
		if !registered {
			_ = loginUnregister(exe)
		}
		return err
	}
	committed = true
	*d = updated
	return nil
}

func (s store) removeLogin(d *device, forget bool) error {
	var cleanup error
	if d != nil && (d.AutoStart || d.LoginDigest != "") {
		d.AutoStart = false
		if !forget {
			if err := s.save(d); err != nil {
				return err
			}
		}
		exe, err := loginDestination(s)
		if err == nil {
			err = loginUnregister(exe)
			if forget && installed(d, exe) {
				err = errors.Join(err, removeHelper(exe))
			}
		}
		cleanup = err
	}
	if forget {
		if err := s.clearPairing(); err != nil {
			return err
		}
		fmt.Println("本机凭据已清除。请确认已在网页撤销设备。转写文件已保留。")
	} else {
		fmt.Println("已停止后台助手并关闭登录自启，保留本机配对。")
	}
	return cleanup
}

func (s store) background(parent context.Context, d *device, exe string) error {
	if err := checkLogin(d, exe); err != nil {
		return err
	}
	self, err := os.Executable()
	if err != nil {
		return errInstallation
	}
	here, err := os.Stat(self)
	actual, e := os.Stat(exe)
	if err != nil || e != nil || !os.SameFile(here, actual) {
		return errInstallation
	}
	api, err := newAPI(d, false)
	if err != nil {
		return err
	}
	defer api.client.CloseIdleConnections()
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	// A previous SEND receipt must be reconciled even after a configuration
	// change. Otherwise never announce a worker with an unusable connector.
	if d.Pending == nil {
		if err := checkSavedConnector(d); err != nil {
			d.LoginIssue = "config"
			return errors.Join(err, s.save(d))
		}
	}
	if d.LoginIssue != "" {
		d.LoginIssue = ""
		if err := s.save(d); err != nil {
			return err
		}
	}
	f, err := os.OpenFile(s.marker(), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return errState
	}
	defer os.Remove(s.marker())
	_, err = fmt.Fprint(f, os.Getpid())
	if f.Close() != nil || err != nil {
		return errState
	}
	go func() {
		stop := time.NewTicker(500 * time.Millisecond)
		defer stop.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-stop.C:
				if !private(s.marker(), false) {
					cancel()
					return
				}
			}
		}
	}()
	defer announcePaired(d)()
	w := worker{s: s, d: d, api: api, log: io.Discard, login: true}
	err = w.run(ctx)
	if errors.Is(err, errRevoked) {
		d.LoginIssue = "revoked"
		d.AutoStart = false
		return errors.Join(err, s.save(d), loginUnregister(exe))
	}
	api.stopped()
	if err != nil && ctx.Err() == nil {
		d.LoginIssue = "stopped"
		if errors.Is(err, errChanged) {
			d.LoginIssue = "config"
		}
		return errors.Join(err, s.save(d))
	}
	return err
}

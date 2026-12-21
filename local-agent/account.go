package main

import (
	"context"
	"errors"
	"fmt"
	"path/filepath"
	"sync"
	"time"

	"databuddy/local-agent/internal/welink"
)

// The first-run console and the explicit Windows link are the only interactive
// paths. Never open a QR automatically during a job or a background heartbeat.
func (p *enterprisePolicy) connectWithLogin(ctx context.Context, s store, actor string) (*welink.Connector, error) {
	check := func() (*welink.Connector, error) {
		c, err := p.connector(ctx, actor)
		if err == nil && actor != "" {
			err = c.VerifyPairing(ctx)
		}
		return c, err
	}
	c, err := check()
	if err == welink.ErrMissing && desktopConsent("未找到 WeLink CLI。请从公司软件中心安装，或联系管理员检查企业安装包。安装完成后，是否重新检测？") {
		c, err = check()
	}
	if err != welink.ErrSignIn {
		return c, err
	}
	// For a paired actor the fixed Windows link already asked for confirmation.
	if actor == "" && !desktopConsent("WeLink CLI 尚未登录或登录已过期。是否在这台电脑上打开官方扫码窗口？请使用登录工作台的本人账号。") {
		return nil, errNoConsent
	}
	// Separate from the running worker's lock. Never pause work for a login.
	lock, e := (store{dir: filepath.Join(s.dir, "interactive-login")}).lock()
	if e != nil {
		return nil, errors.New("无法开始扫码，请检查是否已有登录窗口")
	}
	defer lock.Close()
	if c, err = check(); err != welink.ErrSignIn {
		return c, err
	}
	fmt.Println("请用本人 WeLink 扫描本机登录窗口中的二维码，登录后将自动复查。")
	if e = welink.InteractiveLogin(ctx, filepath.Join(p.dir, "adapter.exe"), p.intact); e != nil {
		return nil, errors.New("扫码未完成，请检查企业登录组件或重新打开扫码窗口")
	}
	return check()
}

func (s store) signIn(ctx context.Context) error {
	d, err := s.load()
	if err != nil {
		return err
	}
	if !d.Approved || !discoverable(d) || !s.running() {
		return errNoConsent
	}
	c, err := d.connector()
	if err != nil || c.ConfigDigest() != d.ConfigDigest {
		return errChanged
	}
	p, err := enterprise()
	if err != nil {
		return err
	}
	if _, err = p.connectWithLogin(ctx, s, d.Actor); err != nil {
		return err
	}
	fmt.Println("本机 WeLink 账号已核对，请返回工作台。")
	return nil
}

// Probe only the signed-in worker's pinned identity. No account name, login
// data or caller-supplied parameters enter the adapter. Coalesce browser tabs.
func accountProbe(d *device) func(context.Context) string {
	if !d.Approved || !d.Enterprise {
		return nil
	}
	snapshot := device{Actor: d.Actor, ConfigPath: d.ConfigPath, ConfigDigest: d.ConfigDigest, Enterprise: true, Server: d.Server}
	var mu sync.Mutex
	var until time.Time
	var state string
	return func(parent context.Context) string {
		mu.Lock()
		defer mu.Unlock()
		if time.Now().Before(until) {
			return state
		}
		ctx, cancel := context.WithTimeout(parent, 12*time.Second)
		defer cancel()
		c, err := snapshot.connector()
		if err == nil && c.ConfigDigest() == snapshot.ConfigDigest {
			state = welink.AccountState(c.VerifyPairing(ctx))
		} else {
			state = "UNAVAILABLE"
		}
		until = time.Now().Add(5 * time.Second)
		return state
	}
}

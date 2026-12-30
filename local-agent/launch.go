package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"

	"databuddy/local-agent/internal/welink"
	"golang.org/x/term"
)

// Only look for an optional IT-provisioned file in the private profile. The
// release folder, current working directory and server never select a CLI.
func initialConfig(s store) (pairOptions, error) {
	if !separateProfile(s) {
		return pairOptions{}, errors.New("请将助手解压到个人配置目录以外的位置")
	}
	path := filepath.Join(s.dir, "welink-cli.json")
	_, err := os.Lstat(path)
	managed := err == nil
	switch {
	case os.IsNotExist(err):
		path, err = prepareExports(s)
		if err != nil {
			return pairOptions{}, err
		}
	case err != nil || !private(s.dir, true) || !private(path, false):
		return pairOptions{}, errState
	}
	connector, err := welink.Load(path)
	if err != nil {
		return pairOptions{}, err
	}
	if managed {
		_, account, _ := connector.LocalSettings()
		if account == "" {
			return pairOptions{}, errors.New("welink-cli.json 缺少本机 CLI 配置，请联系管理员")
		}
		fmt.Println("检测到本人配置目录中的 welink-cli.json。配对时将登记以下操作和目标别名：")
		showSettings(s, connector)
	} else {
		fmt.Println("未配置本机 WeLink CLI。若要连接 CLI，请先配置 welink-cli.json，再重新启动助手。")
	}
	digest := connector.ConfigDigest()
	return pairOptions{config: path, interactive: true, previewDigest: &digest}, nil
}

func separateProfile(s store) bool {
	if !filepath.IsAbs(s.dir) {
		return false
	}
	profile, err := os.Stat(s.dir)
	if os.IsNotExist(err) {
		return true
	}
	exe, exeErr := os.Executable()
	if err != nil || exeErr != nil {
		return false
	}
	bundle, err := os.Stat(filepath.Dir(exe))
	return err == nil && !os.SameFile(profile, bundle)
}

func showConnector(s store, d *device) error {
	connector, err := d.connector()
	if err != nil || connector.ConfigDigest() != d.ConfigDigest {
		// The worker reports any saved receipt before its own config check.
		if d.Approved && d.Pending != nil {
			fmt.Println(errChanged)
			return nil
		}
		return errChanged
	}
	showSettings(s, connector)
	return nil
}

func showSettings(s store, connector *welink.Connector) {
	executable, account, exports := connector.LocalSettings()
	if executable != "" {
		fmt.Printf("WeLink 本机 CLI：%q\n预期 WeLink 账号：%q\n", executable, account)
	}
	if exports != "" {
		if exports == filepath.Join(s.dir, "exports") {
			fmt.Printf("转写文件夹：%s\n", exportLocation())
		} else {
			fmt.Printf("转写文件夹：%q\n", exports)
		}
	}
	fmt.Println("可选操作：获取会议列表、导入转写")
	if targets := connector.Targets(); len(targets) != 0 {
		fmt.Printf("可发送消息的目标别名：%s\n", strings.Join(targets, "、"))
	}
}

// Set only by an IT-built, signed package. Never read an origin from a
// downloaded sidecar, network payload or environment variable.
var studioOrigin string

// start only selects a connector on first pairing. Subsequent launches use
// the exact path and digest already approved for this device.
func start(ctx context.Context) error {
	s, err := defaultStore()
	if err != nil {
		return err
	}
	return s.openDesktop(ctx, false)
}

// The installer and a browser link may launch two consoles almost at once.
// Claim this separate lock before probing WeLink or opening any dialogs.
// Do not use the worker lock here: the launched worker needs it on startup.
func (s store) openDesktop(ctx context.Context, fromLink bool) error {
	if os.MkdirAll(s.dir, 0700) != nil || !private(s.dir, true) {
		return errState
	}
	lock, err := (store{dir: filepath.Join(s.dir, "interactive-start")}).lock()
	if errors.Is(err, errLocked) {
		fmt.Println("助手正在连接，请回到已打开的助手窗口。")
		return nil
	}
	if err != nil {
		return err
	}
	defer lock.Close()
	if s.running() {
		fmt.Println("助手已在后台运行。")
		return nil
	}
	if !term.IsTerminal(int(os.Stdout.Fd())) {
		return errors.New("请在终端中启动助手，勿将本机账号信息重定向到文件")
	}
	// A custom URL may be invoked by an arbitrary site. Require local consent
	// before running an identity check or resuming a paused worker.
	if fromLink && !confirmOpen() {
		return errDeclined
	}
	existing, err := s.load()
	if err == nil && enterpriseDigest != "" && (!existing.Enterprise || existing.Server != studioOrigin) {
		return errProfile
	}
	var renew *device
	if err == nil && existing.LoginIssue == "revoked" {
		// A proxy can reject a session transiently. Confirm that this specific
		// credential is still refused before offering a new enrollment.
		rejected, e := stillRevoked(ctx, existing)
		if e != nil {
			return e
		}
		if rejected {
			renew, err = existing, errNotPaired
		}
	}
	switch {
	case errors.Is(err, errNotPaired):
		if enterpriseDigest == "" && !term.IsTerminal(int(os.Stdin.Fd())) {
			return errors.New("首次启动请在终端中操作")
		}
		fmt.Println("Databuddy 桌面助手")
		server, name := studioOrigin, "我的电脑"
		if server == "" {
			fmt.Print("输入工作台 HTTPS 地址（仅域名和可选端口，如 https://team.example.com）：")
			input := bufio.NewReader(os.Stdin)
			server, err = readPrompt(ctx, input)
			if err != nil {
				return err
			}
			fmt.Print("设备名称（回车使用「我的电脑」）：")
			custom, err := readPrompt(ctx, input)
			if err != nil {
				return err
			}
			if custom != "" {
				name = custom
			}
		} else {
			fmt.Printf("请核对工作台地址 %s，地址不符请退出。\n", server)
		}
		if _, err = newAPI(&device{Server: server}, false); err != nil {
			return err
		}
		var opts pairOptions
		if enterpriseDigest != "" {
			opts, err = managedOptions(ctx, s)
		} else {
			opts, err = initialConfig(s)
		}
		if err != nil {
			return err
		}
		opts.server, opts.name, opts.renew = server, name, renew
		if err := s.pair(ctx, opts); err != nil {
			return err
		}
	case err != nil:
		return err
	}
	return s.manage(ctx, "start")
}

func stillRevoked(ctx context.Context, d *device) (bool, error) {
	if !discoverable(d) || !d.Approved || d.AutoStart || d.LoginIssue != "revoked" {
		return false, errRevoked
	}
	if d.Pending != nil {
		return false, errors.New("旧配对有未确认的外发回执。请在工作台核对发送结果，未替换配对或重新发送")
	}
	api, err := newAPI(d, false)
	if err != nil {
		return false, err
	}
	defer api.client.CloseIdleConnections()
	var reply struct{ State string }
	err = api.post(ctx, "/status", struct{}{}, &reply)
	if errors.Is(err, errRevoked) {
		return true, nil
	}
	if err == nil && reply.State != "ACTIVE" {
		return false, errProtocol
	}
	return false, err
}

func readApproval(ctx context.Context, input *bufio.Reader) error {
	answer, err := readPrompt(ctx, input)
	if err != nil {
		return err
	}
	if !strings.EqualFold(answer, "YES") {
		return errors.New("未授权连接。请在网页拒绝配对或撤销授权，再运行 local-agent forget 清除本机凭据")
	}
	return nil
}

func readPrompt(ctx context.Context, input *bufio.Reader) (string, error) {
	// Allow Ctrl+C to exit while waiting for a line even with signal.NotifyContext.
	done := make(chan []byte, 1)
	go func() {
		line, err := input.ReadSlice('\n')
		if err != nil || input.Buffered() > 0 {
			line = nil
		}
		done <- line
	}()
	select {
	case <-ctx.Done():
		return "", ctx.Err()
	case line := <-done:
		if line == nil {
			return "", errors.New("请按提示逐行输入")
		}
		return strings.TrimSpace(string(line)), nil
	}
}

func exportLocation() string {
	switch runtime.GOOS {
	case "windows":
		return `%APPDATA%\Databuddy\local-agent\exports`
	case "darwin":
		return "~/Library/Application Support/Databuddy/local-agent/exports"
	default:
		if os.Getenv("XDG_CONFIG_HOME") != "" {
			return "$XDG_CONFIG_HOME/Databuddy/local-agent/exports"
		}
		return "~/.config/Databuddy/local-agent/exports"
	}
}

func exportConfig(s store) []byte {
	b, _ := json.Marshal(map[string]string{"exportDir": filepath.Join(s.dir, "exports")})
	return b
}

func isExportConfig(s store, path string) bool {
	if !private(path, false) {
		return false
	}
	raw, err := readLimited(path, 64<<10)
	return err == nil && bytes.Equal(raw, exportConfig(s))
}

// Never overwrite a custom config or silently enable a local executable on a
// fresh start. An exact match lets the user retry after an expired pairing code.
func prepareExports(s store) (string, error) {
	for _, dir := range []string{s.dir, filepath.Join(s.dir, "exports")} {
		if os.MkdirAll(dir, 0700) != nil || !private(dir, true) {
			return "", errState
		}
	}
	path := filepath.Join(s.dir, "welink.json")
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if os.IsExist(err) {
		if !isExportConfig(s, path) {
			return "", errors.New("已存在其他 welink.json，未覆盖。请核对后用 pair 命令手动配对")
		}
		return path, nil
	}
	if err != nil {
		return "", errState
	}
	_, err = f.Write(exportConfig(s))
	if f.Close() != nil || err != nil {
		return "", errState
	}
	return path, nil
}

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
		fmt.Println("将从专用文件夹导入转写，不发送消息。")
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
	connector, err := welink.Load(d.ConfigPath)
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
	fmt.Println("允许操作：获取会议列表、导入转写")
	if targets := connector.Targets(); len(targets) != 0 {
		fmt.Printf("可发送消息的目标别名：%s\n", strings.Join(targets, "、"))
	}
}

// start only selects a connector on first pairing. Subsequent launches use
// the exact path and digest already approved for this device.
func start(ctx context.Context) error {
	if !term.IsTerminal(int(os.Stdout.Fd())) {
		return errors.New("请在终端中启动助手，勿将本机账号信息重定向到文件")
	}
	s, err := defaultStore()
	if err != nil {
		return err
	}
	_, err = s.load()
	switch {
	case errors.Is(err, errNotPaired):
		if !term.IsTerminal(int(os.Stdin.Fd())) {
			return errors.New("首次启动请在终端中操作")
		}
		fmt.Println("Databuddy WeLink 桌面助手")
		fmt.Print("输入工作台 HTTPS 地址（仅域名和可选端口，如 https://team.example.com）：")
		input := bufio.NewReader(os.Stdin)
		server, err := readPrompt(ctx, input)
		if err != nil {
			return err
		}
		if _, err = newAPI(&device{Server: server}, false); err != nil {
			return err
		}
		fmt.Print("设备名称（回车使用「我的电脑」）：")
		name, err := readPrompt(ctx, input)
		if err != nil {
			return err
		}
		if name == "" {
			name = "我的电脑"
		}
		opts, err := initialConfig(s)
		if err != nil {
			return err
		}
		opts.server, opts.name = server, name
		if err := s.pair(ctx, opts); err != nil {
			return err
		}
	case err != nil:
		return err
	}
	fmt.Println("请保持此窗口打开。按 Ctrl+C 停止助手。")
	return s.run(ctx, false, true)
}

// The caller holds the device lock while showing the current owner, prompting
// and persisting this decision. Never approve from redirected input.
func confirmDevice(ctx context.Context) error {
	if !term.IsTerminal(int(os.Stdin.Fd())) {
		return errors.New("首次确认请在终端中操作")
	}
	fmt.Print("请核对网页上的组织、账号、设备指纹和权限。全部一致并同意连接请输入 YES，其他输入退出：")
	return readApproval(ctx, bufio.NewReader(os.Stdin))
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

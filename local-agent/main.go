package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"unicode"
	"unicode/utf16"

	"databuddy/local-agent/internal/welink"
	"golang.org/x/term"
)

var version = "dev"

const usage = `用法
  local-agent start
  local-agent check-cli [--config 绝对路径] [--date YYYY-MM-DD] [--require-protocol welink-cli/v1]
  local-agent pair --server https://host --config welink.json [--name 名称] [--ca root.pem]
  local-agent run
  local-agent status
  local-agent settings
  local-agent pause | resume
  local-agent autostart enable | disable
  local-agent forget
  local-agent --version

配对码请在提示后输入。pair、run、status、forget 支持 --state-dir 指定专用目录。
本机测试可给 pair 和 run 同时加 --allow-loopback-http，仅允许数字回环地址。`

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	// A cancelled installer must never look like a successful exit to NSIS.
	if len(os.Args) >= 2 && os.Args[1] == "commit-install" {
		if len(os.Args) != 4 || (os.Args[3] != "confirmed" && os.Args[3] != "unattended") {
			os.Exit(1)
		}
		s, err := defaultStore()
		paired := false
		if err == nil {
			paired, err = s.commitInstall(ctx, os.Args[2], os.Args[3] == "confirmed")
		}
		stop()
		if err != nil {
			fmt.Print(installDiagnostic(err))
			os.Exit(installExit(err))
		}
		if paired {
			os.Exit(10)
		} // preserve the previous startup/pause choice
		return
	}
	err := command(ctx, os.Args[1:])
	cancelled := ctx.Err() != nil
	stop()
	// Provisioning may rely on the exit status. An interrupted check never
	// counts as a successful verification.
	checking := len(os.Args) > 1 && (os.Args[1] == "check-cli" || os.Args[1] == "commit-update" || os.Args[1] == "check-update")
	if len(os.Args) > 1 && os.Args[1] == "commit-update" && err != nil {
		fmt.Print(installDiagnostic(err))
		os.Exit(installExit(err))
	}
	if err != nil && (!cancelled || checking) {
		fmt.Fprintln(os.Stderr, err)
		if embeddedManifest != "" && len(os.Args) >= 2 && (os.Args[1] == "start" || os.Args[1] == "settings" || os.Args[1] == "open-link") && term.IsTerminal(int(os.Stdin.Fd())) {
			fmt.Println("按回车关闭窗口。")
			_, _ = bufio.NewReader(os.Stdin).ReadString('\n')
		}
		os.Exit(1)
	}
}

func defaultStore() (store, error) {
	base, err := os.UserConfigDir()
	if err != nil {
		return store{}, errState
	}
	return store{dir: filepath.Join(base, "Databuddy", "local-agent")}, nil
}

type pairOptions struct {
	server, config, ca, name string
	loopback, interactive    bool
	previewDigest            *[32]byte
	managed                  *welink.Connector
}

func command(ctx context.Context, args []string) error {
	if len(args) == 0 {
		fmt.Println(usage)
		return nil
	}
	op := args[0]
	if op == "open-link" {
		if len(args) != 2 || (args[1] != "databuddy-assistant://open/" && args[1] != "databuddy-assistant://welink/") || enterpriseDigest == "" || !releasePattern.MatchString(updateStamp) || welink.CheckDesktop() != nil {
			return errInstallation
		}
		s, err := defaultStore()
		if err != nil {
			return err
		}
		if args[1] == "databuddy-assistant://welink/" {
			if !desktopConsent("允许为 " + studioOrigin + " 核对本机 WeLink CLI 登录状态，并在需要时打开官方扫码窗口吗？请使用本人账号。") {
				return errNoConsent
			}
			return s.signIn(ctx)
		}
		if s.running() {
			return nil
		}
		if !confirmOpen() {
			return errNoConsent
		}
		return start(ctx)
	}
	if op == "check-update" && len(args) == 2 {
		return checkUpdate(args[1])
	}
	if op == "commit-update" && len(args) == 3 {
		s, err := defaultStore()
		if err != nil {
			return err
		}
		return s.commitUpdate(ctx, args[1], args[2])
	}
	if op == "check-cli" {
		return checkCLI(ctx, args[1:], os.Stdout)
	}
	if len(args) == 1 {
		switch op {
		case "-h", "--help", "help":
			fmt.Println(usage)
			return nil
		case "--version":
			fmt.Println("Databuddy local-agent", version)
			return nil
		case "start":
			return start(ctx)
		}
	}
	s, err := defaultStore()
	if err != nil {
		return err
	}
	if len(args) == 1 {
		switch op {
		case "settings":
			return s.settings(ctx)
		case "pause", "resume", "background":
			return s.manage(ctx, op)
		}
	}
	if op == "autostart" && len(args) == 2 && (args[1] == "enable" || args[1] == "disable") {
		return s.manage(ctx, args[1])
	}
	home := s
	flags := flag.NewFlagSet("local-agent", flag.ContinueOnError)
	flags.SetOutput(io.Discard) // Never echo unexpected arguments, including a pasted code.
	var opts pairOptions
	if op == "pair" {
		flags.StringVar(&opts.server, "server", "", "")
		flags.StringVar(&opts.config, "config", "", "")
		flags.StringVar(&opts.ca, "ca", "", "")
		flags.StringVar(&opts.name, "name", "我的电脑", "")
	}
	if op == "pair" || op == "run" {
		flags.BoolVar(&opts.loopback, "allow-loopback-http", false, "")
	}
	flags.StringVar(&s.dir, "state-dir", s.dir, "")
	if err := flags.Parse(args[1:]); err != nil || flags.NArg() != 0 || s.dir == "" {
		return errors.New(usage)
	}
	if op == "status" {
		return s.status()
	}
	if op == "forget" && filepath.Clean(s.dir) == home.dir {
		return s.manage(ctx, "forget")
	}
	if op == "pair" {
		return s.pair(ctx, opts)
	}
	if op == "run" {
		return s.run(ctx, opts.loopback)
	}
	if op != "forget" {
		return errors.New(usage)
	}
	lock, err := s.lock()
	if err != nil {
		return err
	}
	defer lock.Close()
	if err := s.clearPairing(); err != nil {
		return err
	}
	fmt.Println("本机凭据已清除，请确认已在网页撤销设备")
	return nil
}

func (s store) run(ctx context.Context, loopback bool) error {
	lock, err := s.lock()
	if err != nil {
		return err
	}
	defer lock.Close()
	d, err := s.load()
	if err != nil {
		return err
	}
	return s.foreground(ctx, d, loopback)
}

func (s store) foreground(ctx context.Context, d *device, loopback bool) error {
	api, err := newAPI(d, loopback)
	if err != nil {
		return err
	}
	defer api.client.CloseIdleConnections()
	// The explicit run command also grants local approval. Neither path can
	// claim work before the account owner approves this device on the web.
	if !d.Approved {
		d.Approved = true
		if err := s.save(d); err != nil {
			return err
		}
	}
	w := worker{s: s, d: d, api: api, log: os.Stderr}
	err = w.run(ctx)
	if !errors.Is(err, errRevoked) {
		api.stopped()
	}
	return err
}

var codePattern = regexp.MustCompile(`^[A-Z2-7]{20}$`)

func readCode(ctx context.Context, offer *desktopOffer) (string, error) {
	var claimed <-chan struct{}
	if offer != nil {
		claimed = offer.claimed
	}
	if offer == nil {
		fmt.Fprint(os.Stderr, "请输入网页上的一次性配对码：")
	} else {
		fmt.Fprint(os.Stderr, "等待工作台自动连接。仅在手动配对时输入一次性配对码：")
	}
	var raw []byte
	var err error
	fd := int(os.Stdin.Fd())
	if term.IsTerminal(fd) {
		// A process-level interrupt handler is installed while the agent runs.
		// Restore echo even if interrupted while waiting for a line.
		state, e := term.GetState(fd)
		if e != nil {
			return "", errors.New("无法安全读取终端输入")
		}
		done := make(chan struct{})
		go func() {
			raw, err = term.ReadPassword(fd)
			close(done)
		}()
		select {
		case <-ctx.Done():
			term.Restore(fd, state)
			return "", ctx.Err()
		case <-claimed:
			term.Restore(fd, state)
			return offer.code, nil
		case <-done:
		}
	} else {
		raw, err = bufio.NewReader(io.LimitReader(os.Stdin, 128)).ReadBytes('\n')
		if err == io.EOF && len(raw) < 128 {
			err = nil
		}
	}
	fmt.Fprintln(os.Stderr)
	code := strings.ToUpper(strings.TrimSpace(string(raw)))
	clear(raw)
	if err != nil || !codePattern.MatchString(code) {
		return "", errors.New("请输入网页显示的 20 位配对码")
	}
	return code, nil
}

func (s store) pair(ctx context.Context, opts pairOptions) error {
	lock, err := s.lock()
	if err != nil {
		return err
	}
	defer lock.Close()
	if _, err := os.Lstat(s.path()); !os.IsNotExist(err) {
		return errors.New("已有配对，请先在网页撤销设备，再使用 forget 清除本机凭据")
	}
	name := strings.TrimSpace(opts.name)
	if name == "" || len(utf16.Encode([]rune(name))) > 60 || strings.IndexFunc(name, unicode.IsControl) >= 0 {
		return errors.New("请填写不超过 60 字的设备名称")
	}
	config, err := filepath.Abs(opts.config)
	if err != nil {
		return errState
	}
	c := opts.managed
	if enterpriseDigest != "" {
		if c == nil || opts.server != studioOrigin || opts.ca != "" || opts.loopback {
			return errors.New("企业安装版请通过开始菜单启动并配对")
		}
	} else {
		c, err = welink.Load(config)
		if err != nil {
			return err
		}
	}
	if opts.previewDigest != nil && *opts.previewDigest != c.ConfigDigest() {
		return errChanged
	}
	var secret [32]byte
	rand.Read(secret[:])
	d := &device{Server: opts.server, ConfigPath: config, ConfigDigest: c.ConfigDigest(), Secret: base64.RawURLEncoding.EncodeToString(secret[:])}
	if enterpriseDigest != "" {
		p, err := enterprise()
		if err != nil {
			return err
		}
		d.Enterprise = true
		_, d.Actor, _ = c.LocalSettings()
		d.CA, err = p.ca()
		if err != nil {
			return err
		}
	} else if opts.ca != "" {
		d.CA, err = readLimited(opts.ca, 1<<20)
		if err != nil || len(d.CA) == 0 {
			return errCA
		}
	}
	api, err := newAPI(d, opts.loopback)
	if err != nil {
		return err
	}
	defer api.client.CloseIdleConnections()
	if browserSHA256 != "" {
		if _, _, err := s.browserRuntime(); err != nil {
			return err
		}
		d.Unified = true
		fmt.Println("桌面助手已就绪。会议、消息发送和本机网页操作由你在工作台分别授权。")
	}
	source := c.MeetingSource()
	var offer *desktopOffer
	stop := func() {}
	if opts.interactive && discoverable(d) && source == "CLI" {
		offer = newOffer()
		var listening bool
		stop, listening = announce(d, offer)
		if !listening {
			fmt.Println("本机检测暂不可用，请在工作台选择「手动连接」。")
			offer = nil
		}
	}
	if source == "EXPORT" {
		fmt.Fprintln(os.Stderr, "会议仅从本机专用文件夹导入，请使用网页「转写文件夹」的配对码。")
	} else if offer == nil {
		fmt.Fprintln(os.Stderr, "会议由本机 WeLink CLI 读取，请使用网页「本机 WeLink CLI」的配对码。")
	}
	code, err := readCode(ctx, offer)
	stop()
	if err != nil {
		return err
	}
	if err := c.VerifyPairing(ctx); err != nil {
		return err
	}
	// The user may have changed the configuration while entering the code.
	current, err := d.connector()
	if err != nil || current.ConfigDigest() != d.ConfigDigest {
		return errChanged
	}
	body := map[string]any{"code": code, "name": name, "secret": d.Secret, "capabilities": c.Capabilities(),
		"targets": c.Targets(), "meetingSource": source}
	if d.Unified {
		body["unified"] = true
	}
	var paired struct{ DeviceID, Fingerprint, Actor, TenantName string }
	if err := api.post(ctx, "/pair", body, &paired); err != nil {
		if errors.Is(err, errRefused) {
			return errors.New("配对未成功。请核对网页与本机的会议来源是否一致、配对码是否有效，以及服务与助手版本是否匹配")
		}
		return err
	}
	if !uuid.MatchString(paired.DeviceID) || paired.Fingerprint != d.fingerprint() ||
		!displayable(paired.Actor) || !displayable(paired.TenantName) {
		return errProtocol
	}
	if d.Enterprise && d.Actor != paired.Actor {
		return errors.New("本机 WeLink 与工作台账号不一致。请在网页拒绝本次配对，切换到本人账号后重试")
	}
	d.ID = paired.DeviceID
	d.Actor, d.TenantName = paired.Actor, paired.TenantName
	if offer != nil && code == offer.code {
		// Keep the unapproved device in memory only. No persistent grant,
		// startup item or work until BOTH the OS user and web user agree.
		if !confirmDesktop(d) {
			return errors.New("已取消连接，没有保存本机配对。需要时请重新启动助手")
		}
		defer announcePaired(d)()
		dest, err := loginDestination(s)
		if err != nil {
			return err
		}
		return s.enable(ctx, d, dest)
	}
	if err := s.save(d); err != nil {
		return errors.New("保存失败，请在网页撤销刚配对的设备并检查目录权限")
	}
	if !opts.interactive {
		d.showOwner()
		fmt.Println("请确认工作台账号属于本人，并在网页核对指纹后授权。信息不符请停止并撤销设备。")
		fmt.Println("确认无误后运行 local-agent run 即同意连接。")
	}
	return nil
}

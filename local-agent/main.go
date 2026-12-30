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
	"time"
	"unicode"
	"unicode/utf16"

	"databuddy/local-agent/internal/welink"
	"golang.org/x/term"
)

var version = "dev"
var errDeclined = errors.New("已取消本次连接，未开启新的授权")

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
		connecting := len(os.Args) >= 2 && (os.Args[1] == "start" || os.Args[1] == "open-link")
		managed := connecting && enterpriseDigest != "" && releasePattern.MatchString(updateStamp)
		if managed && errors.Is(err, errRefused) {
			err = errors.New("工作台未接受连接。请核对本人登录账号与权限，回到网页重新连接")
		}
		fmt.Fprintln(os.Stderr, err)
		if !errors.Is(err, errDeclined) && embeddedManifest != "" && len(os.Args) >= 2 {
			if managed {
				connectionFailure(err.Error())
			} else if (connecting || os.Args[1] == "settings") && term.IsTerminal(int(os.Stdin.Fd())) {
				fmt.Println("按回车关闭窗口。")
				_, _ = bufio.NewReader(os.Stdin).ReadString('\n')
			}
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
	renew                    *device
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
				return errDeclined
			}
			return s.signIn(ctx)
		}
		return s.openDesktop(ctx, true)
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
	if offer != nil {
		// Never start a terminal reader on the standard desktop route. Only
		// the same-origin loopback claim can unlock this one-time exchange.
		fmt.Fprintln(os.Stderr, "请回到工作台继续连接，保持此窗口打开即可。")
		if wait(ctx, 5*time.Minute, offer.claimed) && ctx.Err() == nil {
			return offer.code, nil
		}
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		return "", errors.New("未收到工作台的连接请求。请在浏览器允许本站访问本地网络，再从工作台重新连接，无需重装")
	}
	fmt.Fprint(os.Stderr, "请输入网页上的一次性配对码：")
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
	if _, err := os.Lstat(s.path()); opts.renew == nil && !os.IsNotExist(err) {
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
		if opts.renew != nil {
			if err := s.checkRenewal(opts.renew, d); err != nil {
				return err
			}
		}
		d.CA, err = p.ca()
		if err != nil {
			return err
		}
	} else if opts.renew != nil {
		return errRevoked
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
	if opts.interactive && d.Enterprise && d.Unified {
		if source != "CLI" || !discoverable(d) {
			return errInstallation
		}
		offer = newOffer()
		stop, err := listenForEnrollment(ctx, func() (func(), bool) { return announce(d, offer) })
		if err != nil {
			return err
		}
		// Keep the listener across the modal. Never vacate the port between
		// a signed-in tab's challenge and the local consent proof.
		defer stop()
	} else if opts.renew != nil {
		return errInstallation
	} else if source == "EXPORT" {
		fmt.Fprintln(os.Stderr, "会议仅从本机专用文件夹导入，请使用网页「转写文件夹」的配对码。")
	} else {
		fmt.Fprintln(os.Stderr, "会议由本机 WeLink CLI 读取，请使用网页「本机 WeLink CLI」的配对码。")
	}
	code, err := readCode(ctx, offer)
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
	if err := api.registerDesktop(ctx, body, &paired); err != nil {
		if errors.Is(err, errRefused) {
			if offer != nil {
				return errors.New("连接请求未通过校验或已失效。请回到工作台重新连接，无需重装")
			}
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
	if offer != nil {
		// Keep the unapproved device in memory only. No persistent grant,
		// startup item or work until BOTH the OS user and web user agree.
		if !confirmDesktop(d, opts.renew != nil) {
			offer.declined.Store(true)
			wait(ctx, 8*time.Second, offer.noticed)
			return errDeclined
		}
		offer.confirmed.Store(&paired.DeviceID)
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

// Only retry the fixed loopback endpoint. Never switch ports, interrupt an
// existing process, or ask the user for a credential on the enterprise route.
func listenForEnrollment(ctx context.Context, listen func() (func(), bool)) (func(), error) {
	for attempt := 0; ; attempt++ {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if stop, ok := listen(); ok {
			return stop, nil
		}
		if attempt == 4 {
			return nil, errors.New("本机连接端口 47831 暂不可用。请稍后从工作台重新连接。若持续失败，请联系管理员检查端口占用或终端策略，无需重装")
		}
		if attempt == 0 {
			fmt.Println("本机连接暂不可用，助手正在重试。无需重新安装。")
		}
		wait(ctx, 1500*time.Millisecond, nil)
	}
}

// Retry only a transport outage or temporary server response. Preserve the
// one-time code and secret. A consumed challenge is refused by the server.
func (a *API) registerDesktop(ctx context.Context, body, reply any) error {
	var retry backoff
	for i := 0; ; i++ {
		if err := ctx.Err(); err != nil {
			return err
		}
		err := a.post(ctx, "/pair", body, reply)
		if !errors.Is(err, errRetry) || i == 2 {
			return err
		}
		fmt.Println("连接暂时中断，助手正在重试。无需重新安装。")
		wait(ctx, retry.next(), nil)
	}
}

// The device lock is held. Do not delete the old profile or inherit any
// permissions. Only a successful dual-consent enable can replace the file.
func (s store) checkRenewal(old, next *device) error {
	current, err := s.load()
	if err != nil || current.authorization() != old.authorization() || current.LoginIssue != "revoked" ||
		!current.Enterprise || !current.Unified || !current.Approved || current.AutoStart || current.Pending != nil ||
		current.Server != next.Server || current.Actor != next.Actor || current.Actor != old.Actor || current.Server != old.Server {
		return errors.New("原配对与当前工号或工作台不符，或状态已改变。已保留原配对，请核对后重试")
	}
	next.LoginDigest, next.LastSend = current.LoginDigest, current.LastSend
	return nil
}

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
	err := command(ctx, os.Args[1:])
	cancelled := ctx.Err() != nil
	stop()
	if err != nil && !cancelled {
		fmt.Fprintln(os.Stderr, err)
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
}

func command(ctx context.Context, args []string) error {
	if len(args) == 0 {
		fmt.Println(usage)
		return nil
	}
	op := args[0]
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
	if err := os.Remove(s.path()); err != nil && !os.IsNotExist(err) {
		return errState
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

func readCode(ctx context.Context) (string, error) {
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
	c, err := welink.Load(config)
	if err != nil {
		return err
	}
	if opts.previewDigest != nil && *opts.previewDigest != c.ConfigDigest() {
		return errChanged
	}
	var secret [32]byte
	rand.Read(secret[:])
	d := &device{Server: opts.server, ConfigPath: config, ConfigDigest: c.ConfigDigest(), Secret: base64.RawURLEncoding.EncodeToString(secret[:])}
	if opts.ca != "" {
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
	code, err := readCode(ctx)
	if err != nil {
		return err
	}
	body := map[string]any{"code": code, "name": name, "secret": d.Secret, "capabilities": c.Capabilities(), "targets": c.Targets()}
	var paired struct{ DeviceID, Fingerprint, Actor, TenantName string }
	if err := api.post(ctx, "/pair", body, &paired); err != nil {
		return err
	}
	if !uuid.MatchString(paired.DeviceID) || paired.Fingerprint != d.fingerprint() ||
		!displayable(paired.Actor) || !displayable(paired.TenantName) {
		return errProtocol
	}
	d.ID = paired.DeviceID
	d.Actor, d.TenantName = paired.Actor, paired.TenantName
	if err := s.save(d); err != nil {
		return errors.New("保存失败，请在网页撤销刚配对的设备并检查目录权限")
	}
	if !opts.interactive {
		d.showOwner()
		fmt.Println("请确认账号和组织均属于本人，并在网页核对指纹后授权。信息不符请停止并撤销设备。")
		fmt.Println("确认无误后运行 local-agent run 即同意连接。")
	}
	return nil
}

// Package welink is the workstation boundary for WeLink. The network can choose
// an advertised operation and supply its data, never a path, command or argv.
package welink

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"time"
)

// Error has only static messages safe for local diagnostics. An ambiguous
// operation may have reached WeLink and must not be retried.
type Error struct {
	Code, Message string
	Ambiguous     bool
}

func (e *Error) Error() string { return e.Message }

var (
	badInput         = &Error{Code: "BAD_INPUT", Message: "请求字段或格式不符合要求"}
	identityMismatch = &Error{Code: "WRONG_ACCOUNT", Message: "本机 WeLink 登录身份未通过核验，请检查当前账号和企业"}
	denied           = &Error{Code: "NOT_ALLOWED", Message: "本机未授权此操作或目标"}
	notFound         = &Error{Code: "NOT_FOUND", Message: "找不到指定会议"}
	invalid          = &Error{Code: "INVALID_RESULT", Message: "请检查导出格式、数据长度及会议编号是否重复，或检查适配器回复"}
	failed           = &Error{Code: "CONNECTOR_FAILED", Message: "请在本机检查连接配置、目录权限或适配器登录状态"}
	timedOut         = &Error{Code: "TIMEOUT", Message: "操作超时或已取消"}
	uncertain        = &Error{Code: "SEND_UNCERTAIN", Message: "无法确认发送结果，请在 WeLink 核对，不要重发", Ambiguous: true}
)

type config struct {
	Protocol        *string             `json:"protocol,omitempty"`
	ExportDir       string              `json:"exportDir,omitempty"`
	Executable      string              `json:"executable,omitempty"`
	ExpectedAccount string              `json:"expectedAccount,omitempty"`
	Commands        map[string][]string `json:"commands,omitempty"`
	Targets         map[string]string   `json:"targets,omitempty"`
	TimeoutSeconds  int                 `json:"timeoutSeconds,omitempty"`
}

type Connector struct {
	cfg                        config
	verifyFiles                func() bool
	digest                     [32]byte
	exportInfo, executableInfo os.FileInfo
}

func writableByOthers(info os.FileInfo) bool {
	return runtime.GOOS != "windows" && info.Mode().Perm()&0022 != 0
}

func Load(path string) (*Connector, error) {
	const maxConfig = 64 << 10
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || writableByOthers(info) || info.Size() > maxConfig {
		return nil, errors.New("请检查连接配置文件位置及写入权限，不能使用符号链接")
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, failed
	}
	defer f.Close()
	actual, err := f.Stat()
	if err != nil || !os.SameFile(info, actual) {
		return nil, failed
	}
	raw, err := io.ReadAll(io.LimitReader(f, maxConfig+1))
	c := &Connector{digest: sha256.Sum256(raw)}
	if err != nil || len(raw) > maxConfig || !decode(raw, &c.cfg) {
		return nil, errors.New("请检查连接配置 JSON 格式及字段")
	}
	if c.cfg.Executable != "" && runtime.GOOS != "windows" && actual.Mode().Perm()&0077 != 0 {
		return nil, errors.New("本机账号配置只能由本人读取，请设置文件权限为 0600")
	}
	if err := c.validate(); err != nil {
		return nil, err
	}
	return c, nil
}

func (c *Connector) validate() error {
	cfg := &c.cfg
	if cfg.Protocol != nil && (*cfg.Protocol != ProtocolV1 || len(cfg.Commands) == 0) {
		return ErrProtocol
	}
	if cfg.TimeoutSeconds == 0 {
		cfg.TimeoutSeconds = 25
	}
	if cfg.TimeoutSeconds < 1 || cfg.TimeoutSeconds > 90 {
		return errors.New("timeoutSeconds 应为 1 到 90 的整数")
	}
	for op, argv := range cfg.Commands {
		if (op != "IDENTITY" && op != "LIST" && op != "IMPORT" && op != "SEND" && op != "MINUTES") || len(argv) == 0 || len(argv) > 32 {
			return errors.New("commands 只接受 IDENTITY、LIST、IMPORT、MINUTES 和 SEND，各需 1 到 32 个固定参数")
		}
		for _, arg := range argv {
			if !singleLine(arg, 256) {
				return errors.New("请检查适配器固定参数的长度及格式")
			}
		}
	}
	if cfg.Commands["MINUTES"] != nil && (c.Protocol() != ProtocolV1 || cfg.ExportDir != "") {
		return ErrProtocol
	}
	if cfg.ExportDir != "" {
		info, err := os.Lstat(filepath.Clean(cfg.ExportDir))
		if err != nil || !filepath.IsAbs(cfg.ExportDir) || !info.IsDir() || writableByOthers(info) ||
			cfg.Commands["LIST"] != nil || cfg.Commands["IMPORT"] != nil {
			return errors.New("exportDir 需指定已存在的专用绝对目录，禁止符号链接、他人写入或同时配置读取命令")
		}
		c.exportInfo = info
	} else if cfg.Commands["LIST"] == nil || cfg.Commands["IMPORT"] == nil {
		return errors.New("请指定 exportDir 或同时配置 LIST 和 IMPORT")
	}
	if (cfg.Commands["SEND"] != nil) != (len(cfg.Targets) > 0) || len(cfg.Targets) > 20 {
		return errors.New("外发须同时设置 SEND 和 1 到 20 个本机收件目标")
	}
	for alias, target := range cfg.Targets {
		if !aliasPattern.MatchString(alias) || !singleLine(target, 256) || strings.TrimSpace(target) != target {
			return errors.New("请检查本机收件别名与真实目标")
		}
	}
	if len(cfg.Commands) > 0 {
		if cfg.Commands["IDENTITY"] == nil || !singleLine(cfg.ExpectedAccount, 256) || strings.TrimSpace(cfg.ExpectedAccount) != cfg.ExpectedAccount {
			return errors.New("使用适配器须配置 IDENTITY 和本人固定的 expectedAccount")
		}
		if cfg.ExportDir != "" && cfg.Commands["SEND"] == nil {
			return errors.New("仅从导出目录读取时请移除适配器配置")
		}
		if err := requireDesktop(); err != nil {
			return err
		}
		info, ok := executable(cfg.Executable)
		if !ok {
			return errors.New("请使用受信任的本机原生程序绝对路径，禁止符号链接、脚本或命令解释器")
		}
		c.executableInfo = info
	} else if cfg.Executable != "" || cfg.ExpectedAccount != "" {
		return errors.New("配置 executable 时须同时设置 commands")
	}
	return nil
}

func (c *Connector) ConfigDigest() [32]byte { return c.digest }

// Protocol is empty for pre-versioned configurations. Never rewrite them:
// the local device grant covers the exact configuration bytes.
func (c *Connector) Protocol() string {
	if c.cfg.Protocol == nil {
		return ""
	}
	return *c.cfg.Protocol
}

// MeetingSource follows the same validated LIST/IMPORT route as Execute.
// A local SEND command never turns an export folder into a CLI meeting feed.
func (c *Connector) MeetingSource() string {
	if c.exportInfo != nil {
		return "EXPORT"
	}
	return "CLI"
}

// LocalSettings returns private settings for display on this workstation only.
// These fields must never be sent through the server API.
func (c *Connector) LocalSettings() (executable, expectedAccount, exportDir string) {
	return c.cfg.Executable, c.cfg.ExpectedAccount, c.cfg.ExportDir
}

// CanReadMinutes requires a local adapter bound to the paired Studio actor.
// MINUTES is negotiated on claims, never added to the pairing capabilities.
func (c *Connector) CanReadMinutes(actor string) bool {
	return actor != "" && actor == c.cfg.ExpectedAccount && c.supportsMinutes()
}

// A managed profile uses a fixed signed subcommand. A user-managed profile
// must explicitly bind the command in its digest-covered configuration.
func (c *Connector) supportsMinutes() bool {
	return c.Protocol() == ProtocolV1 && c.MeetingSource() == "CLI" && c.executableInfo != nil &&
		!strings.EqualFold(c.cfg.ExpectedAccount, "default") &&
		len(c.cfg.Commands["LIST"]) > 0 && (c.verifyFiles != nil || len(c.cfg.Commands["MINUTES"]) > 0)
}

func (c *Connector) Capabilities() []string {
	ops := []string{"LIST", "IMPORT"}
	if len(c.cfg.Targets) > 0 {
		ops = append(ops, "SEND")
	}
	return ops
}

func (c *Connector) Targets() []string {
	aliases := make([]string, 0, len(c.cfg.Targets))
	for alias := range c.cfg.Targets {
		aliases = append(aliases, alias)
	}
	slices.Sort(aliases)
	return aliases
}

func (c *Connector) Execute(ctx context.Context, jobID, op string, input json.RawMessage) (json.RawMessage, error) {
	ctx, cancel := context.WithTimeout(ctx, time.Duration(c.cfg.TimeoutSeconds)*time.Second)
	defer cancel()
	if ctx.Err() != nil {
		return nil, timedOut
	}
	req, err := c.request(jobID, op, input)
	if err != nil {
		return nil, err
	}
	if c.exportInfo != nil && op != "SEND" {
		return c.readExports(ctx, req)
	}
	return c.invoke(ctx, req)
}

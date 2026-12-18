package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"path/filepath"
	"time"

	"databuddy/local-agent/internal/welink"
)

// checkCLI is intentionally independent of pairing, saved grants and the
// workstation service. Output may be redirected into deployment logs.
func checkCLI(ctx context.Context, args []string, out io.Writer) error {
	var path, date, required string
	usageError := errors.New("用法 local-agent check-cli [--config 绝对路径] [--date YYYY-MM-DD] [--require-protocol 协议版本]")
	configError := errors.New("请检查本人 WeLink CLI 配置、文件权限和本机程序")
	flags := flag.NewFlagSet("check-cli", flag.ContinueOnError)
	flags.SetOutput(io.Discard)
	flags.Func("require-protocol", "", func(value string) error {
		if required != "" || value != welink.ProtocolV1 {
			return usageError
		}
		required = value
		return nil
	})
	flags.Func("config", "", func(value string) error {
		if path != "" || !filepath.IsAbs(value) {
			return usageError
		}
		path = value
		return nil
	})
	flags.Func("date", "", func(value string) error {
		day, err := time.Parse(time.DateOnly, value)
		if date != "" || err != nil || day.Year() < 1970 {
			return usageError
		}
		date = value
		return nil
	})
	if flags.Parse(args) != nil || flags.NArg() != 0 {
		return usageError
	}
	var connector *welink.Connector
	var err error
	if enterpriseDigest != "" {
		if path != "" {
			return usageError
		}
		s, e := defaultStore()
		if e != nil {
			return configError
		}
		if d, e := s.load(); e == nil {
			// An existing personal grant keeps its approved connector on upgrade.
			connector, err = d.connector()
			if err == nil && connector.ConfigDigest() != d.ConfigDigest {
				return errChanged
			}
		} else if e == errNotPaired {
			p, e := enterprise()
			if e != nil {
				return e
			}
			connector, err = p.connector(ctx, "")
		} else {
			return configError
		}
	} else {
		if path == "" {
			s, err := defaultStore()
			if err != nil || !filepath.IsAbs(s.dir) || !private(s.dir, true) {
				return configError
			}
			path = filepath.Join(s.dir, "welink-cli.json")
		}
		if !private(path, false) {
			return configError
		}
		connector, err = welink.Load(path)
	}
	if errors.Is(err, welink.ErrDesktop) {
		return welink.ErrDesktop
	}
	if errors.Is(err, welink.ErrProtocol) {
		return welink.ErrProtocol
	}
	if err != nil {
		return configError
	}
	if required != "" && connector.Protocol() != required {
		return welink.ErrProtocol
	}
	if connector.MeetingSource() != "CLI" {
		return errors.New("会议来源为转写文件夹，请使用本机 WeLink CLI 会议配置")
	}
	message := "本机 WeLink CLI 身份核验通过"
	if date == "" {
		if err := connector.VerifyPairing(ctx); errors.Is(err, welink.ErrProtocol) {
			return welink.ErrProtocol
		} else if err != nil {
			return errors.New("本机 WeLink CLI 身份核验失败，请检查登录状态和预期账号")
		}
	} else {
		count, err := connector.CheckMeetingList(ctx, date)
		if errors.Is(err, welink.ErrProtocol) {
			return welink.ErrProtocol
		}
		if err != nil {
			return errors.New("本机 WeLink CLI 自检失败，请检查登录状态、账号和会议列表协议")
		}
		message += fmt.Sprintf("，会议列表校验通过，共 %d 场", count)
	}
	if protocol := connector.Protocol(); protocol != "" {
		message += "，协议 " + protocol
	}
	if _, err := fmt.Fprintln(out, message); err != nil {
		return errors.New("无法写入自检结果")
	}
	return nil
}

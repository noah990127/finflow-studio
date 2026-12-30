package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"os"
	"time"

	"golang.org/x/term"
)

func (s store) status() error {
	d, err := s.load()
	if errors.Is(err, errNotPaired) {
		fmt.Println(errNotPaired)
		return nil
	}
	if err != nil {
		return err
	}
	fmt.Println("本机已保存配对")
	d.showOwner()
	if updateStamp != "" && d.Enterprise && d.Unified {
		fmt.Println("企业桌面助手版本", version)
		if d.AutoStart {
			fmt.Println("后台只检查新版本，确认后才会下载并安装。")
		}
	}
	if d.AutoStart {
		exe, err := loginDestination(s)
		if err == nil {
			err = checkLogin(d, exe)
		}
		if err != nil {
			fmt.Println("登录自启：需要检查。", err)
		} else {
			fmt.Println("登录自启：已开启（以系统登录项设置为准）")
		}
	} else {
		fmt.Println("登录自启：已关闭")
	}
	if s.running() {
		fmt.Println("后台助手：运行中")
	} else {
		fmt.Println("后台助手：未运行")
	}
	switch d.LoginIssue {
	case "revoked":
		fmt.Println(errRevoked)
	case "config":
		fmt.Println(errChanged)
	case "stopped":
		fmt.Println("后台助手已异常停止。请检查配置或运行 local-agent run 查看原因")
	}
	if err := showConnector(s, d); err != nil {
		fmt.Println(err)
	}
	if d.Pending != nil {
		fmt.Println("有待确认的外发回执，请运行助手并在网页核对")
	}
	return nil
}

func (s store) checkUpdate(ctx context.Context) error {
	d, err := s.load()
	if err != nil {
		return err
	}
	if !d.Enterprise || !d.Unified || !releasePattern.MatchString(updateStamp) || d.Server != studioOrigin {
		return errors.New("请使用公司发布的标准版桌面助手")
	}
	if !d.Approved || !d.AutoStart || !s.running() {
		return errors.New("请先在工作台授权本机，开启登录自启并恢复后台运行")
	}
	api, err := newAPI(d, false)
	if err != nil {
		return err
	}
	var reply struct{ Accepted bool }
	if err = api.post(ctx, "/update/check", map[string]bool{"confirmed": true}, &reply); err != nil {
		if err == errRefused {
			return errors.New("请在工作台查看助手连接与更新状态，稍后重试")
		}
		return err
	}
	if !reply.Accepted {
		return errProtocol
	}
	fmt.Println("已请求后台助手检查更新。可在 Windows 任务栏的助手图标或工作台查看进度和结果。")
	return nil
}

func (s store) settings(ctx context.Context) error {
	if !term.IsTerminal(int(os.Stdin.Fd())) || !term.IsTerminal(int(os.Stdout.Fd())) {
		return errors.New("请在终端中打开助手设置")
	}
	if err := s.status(); err != nil {
		return err
	}
	fmt.Println("\n1 恢复后台运行   2 暂停至下次登录")
	fmt.Println("3 开启登录自启   4 停止并关闭自启   5 清除本机配对")
	var client *API
	var offer string
	if releasePattern.MatchString(updateStamp) {
		client, offer = s.showUpdate(ctx)
		fmt.Println("6 立即检查更新（只检查）")
		if offer != "" {
			defer client.client.CloseIdleConnections()
			fmt.Println("7 确认立即更新。" + installWarning)
		}
	}
	fmt.Print("输入序号，直接回车退出：")
	input := bufio.NewReader(os.Stdin)
	answer, err := readPrompt(ctx, input)
	if err != nil {
		return err
	}
	switch answer {
	case "":
		return nil
	case "1":
		return s.manage(ctx, "resume")
	case "2":
		return s.manage(ctx, "pause")
	case "3":
		return s.manage(ctx, "enable")
	case "4":
		return s.manage(ctx, "disable")
	case "6":
		return s.checkUpdate(ctx)
	case "7":
		if offer == "" || !s.running() {
			return errors.New("当前没有可确认的更新，请先在后台运行助手并检查更新")
		}
		if err := client.confirmInstall(ctx, offer); err != nil {
			return err
		}
		fmt.Println("已确认本次更新，可在任务栏或工作台查看进度。")
		return nil
	case "5":
		fmt.Print("停止助手、移除登录项并清除本机凭据。输入 YES 确认：")
		if err := readApproval(ctx, input); err != nil {
			return errors.New("已取消清除配对")
		}
		return s.manage(ctx, "forget")
	}
	return errors.New("请输入菜单中的序号")
}

func (s store) showUpdate(ctx context.Context) (*API, string) {
	d, err := s.load()
	if err != nil || !d.Approved || !d.Unified || !d.Enterprise || d.Server != studioOrigin || !d.AutoStart {
		return nil, ""
	}
	api, err := newAPI(d, false)
	if err != nil {
		return nil, ""
	}
	state, err := api.readUpdate(ctx)
	if err != nil {
		api.client.CloseIdleConnections()
		fmt.Println("暂时无法读取更新进度，请查看任务栏的助手图标。")
		return nil, ""
	}
	fmt.Println("更新状态 ·", state.text(time.Now()))
	if v := state.Update; v != nil && !v.UpdatedAt.IsZero() && versionLabel.MatchString(v.UpdatedVersion) {
		fmt.Println("上次更新成功 ·", v.UpdatedVersion, v.UpdatedAt.Local().Format("2006-01-02 15:04"))
	}
	if offer := state.installOffer(); offer != "" && s.running() {
		return api, offer
	}
	api.client.CloseIdleConnections()
	return nil, ""
}

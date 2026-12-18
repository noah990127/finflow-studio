package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"os"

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
			fmt.Println("自动更新已开启。后台运行时检查，任务空闲后安装。")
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

func (s store) settings(ctx context.Context) error {
	if !term.IsTerminal(int(os.Stdin.Fd())) || !term.IsTerminal(int(os.Stdout.Fd())) {
		return errors.New("请在终端中打开助手设置")
	}
	if err := s.status(); err != nil {
		return err
	}
	fmt.Println("\n1 恢复后台运行   2 暂停至下次登录")
	fmt.Println("3 开启登录自启   4 停止并关闭自启   5 清除本机配对")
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
	case "5":
		fmt.Print("停止助手、移除登录项并清除本机凭据。输入 YES 确认：")
		if err := readApproval(ctx, input); err != nil {
			return errors.New("已取消清除配对")
		}
		return s.manage(ctx, "forget")
	}
	return errors.New("请输入菜单中的序号")
}

package main

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
)

func loginEntry(exe string) (loginFile, error) {
	base, err := os.UserConfigDir()
	if err != nil || !validLoginPath(base) || !validLoginPath(exe) {
		return loginFile{}, errLoginFile
	}
	// Desktop Entry forbids '=' in the executable name. GIO looks up the
	// executable before expanding %% to %, so a literal '%' is unreliable.
	if strings.ContainsAny(exe, "=%") {
		return loginFile{}, errors.New("助手安装路径包含 = 或 %，无法设置桌面登录启动。可使用 run 手动运行")
	}
	// Exec has two escaping layers. Desktop keys decode backslashes before
	// the Exec parser handles double quotes.
	quoted := strings.NewReplacer(
		`\`, `\\\\`, `"`, `\\"`, `$`, `\\$`, "`", "\\\\`",
	).Replace(exe)
	return loginFile{
		path: filepath.Join(base, "autostart", loginLabel+".desktop"),
		content: `[Desktop Entry]
Type=Application
Name=Databuddy WeLink Desktop Assistant
Name[zh_CN]=Databuddy WeLink 桌面助手
Exec="` + quoted + `" background
Terminal=false
`,
	}, nil
}

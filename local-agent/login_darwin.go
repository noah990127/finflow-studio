package main

import (
	"html"
	"os"
	"path/filepath"
	"strings"
)

func loginEntry(exe string) (loginFile, error) {
	home, err := os.UserHomeDir()
	if err != nil || !validLoginPath(home) || !validLoginPath(exe) || strings.ContainsAny(exe, "\ufffe\uffff") {
		return loginFile{}, errLoginFile
	}
	// launchd reads this user's LaunchAgents at login. RunAtLoad starts one
	// process and leaves it stopped when the user quits the assistant.
	return loginFile{
		path: filepath.Join(home, "Library", "LaunchAgents", loginLabel+".plist"),
		content: `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>` + loginLabel + `</string>
  <key>ProgramArguments</key>
  <array>
    <string>` + html.EscapeString(exe) + `</string>
    <string>background</string>
  </array>
  <key>RunAtLoad</key><true/>
</dict>
</plist>
`,
	}, nil
}

package main

import (
	"context"
	"os/exec"
)

// System Notification Center routes AppleScript activation to the script host.
// Do not install a URL handler or accept launch arguments from a notification.
func nativeNotification(ctx context.Context, _ string, body string, ready chan<- bool) {
	const script = "on run argv\n display notification (item 1 of argv) with title (item 2 of argv)\nend run"
	ready <- exec.CommandContext(ctx, "/usr/bin/osascript", "-e", script, body, notificationTitle).Run() == nil
}

package welink

import (
	"os/exec"
	"syscall"

	"golang.org/x/sys/windows"
)

func configureConsole(cmd *exec.Cmd) {
	// The GUI helper has no console. Do not allocate one for each CLI call.
	// Foreground runs still share their existing console with the adapter.
	if cp, _ := windows.GetConsoleCP(); cp == 0 {
		cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: windows.CREATE_NO_WINDOW}
	}
}

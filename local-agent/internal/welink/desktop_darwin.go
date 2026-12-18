package welink

import (
	"os"
	"syscall"
)

func interactiveDesktop() bool {
	console, err := os.Stat("/dev/console")
	return err == nil && os.Geteuid() != 0 && os.Geteuid() == os.Getuid() && console.Sys().(*syscall.Stat_t).Uid == uint32(os.Geteuid())
}

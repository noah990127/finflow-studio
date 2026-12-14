//go:build unix

package welink

import (
	"os"
	"syscall"
)

// Avoid blocking if a named pipe replaces a file between Lstat and Open.
const exportFlags = os.O_RDONLY | syscall.O_NONBLOCK

func personalExport(_ *os.File, info os.FileInfo) bool {
	st, ok := info.Sys().(*syscall.Stat_t)
	return ok && st.Nlink == 1 && int(st.Uid) == os.Geteuid()
}

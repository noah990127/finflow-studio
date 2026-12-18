package welink

import (
	"net"
	"os"
	"path/filepath"
	"regexp"
	"syscall"
	"time"
)

var localX = regexp.MustCompile(`^:([0-9]{1,5})(?:\.[0-9]+)?$`)

func sessionSocket(path string, allowSystem bool) bool {
	info, err := os.Lstat(path)
	if err != nil || info.Mode()&os.ModeSocket == 0 {
		return false
	}
	uid := info.Sys().(*syscall.Stat_t).Uid
	if uid != uint32(os.Geteuid()) && !(allowSystem && uid == 0) {
		return false
	}
	// A stale display socket can survive logout. Reject it before starting a native process.
	connection, err := net.DialTimeout("unix", path, 350*time.Millisecond)
	if err != nil {
		return false
	}
	_ = connection.Close()
	return true
}

func interactiveDesktop() bool {
	if os.Geteuid() == 0 || os.Getuid() != os.Geteuid() {
		return false
	}
	for _, path := range []string{"/.dockerenv", "/run/.containerenv", "/run/systemd/container"} {
		if _, err := os.Lstat(path); !os.IsNotExist(err) {
			return false
		}
	}
	if wayland := os.Getenv("WAYLAND_DISPLAY"); wayland != "" {
		dir := os.Getenv("XDG_RUNTIME_DIR")
		if filepath.IsAbs(wayland) && sessionSocket(wayland, false) {
			return true
		}
		if filepath.IsAbs(dir) && filepath.Base(wayland) == wayland && sessionSocket(filepath.Join(dir, wayland), false) {
			return true
		}
	}
	display := localX.FindStringSubmatch(os.Getenv("DISPLAY"))
	return display != nil && sessionSocket("/tmp/.X11-unix/X"+display[1], true)
}

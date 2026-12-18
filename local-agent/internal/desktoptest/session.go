// Package desktoptest provides a user-owned Unix socket to CLI process tests in
// headless Linux development shells. It is never linked into the shipped helper.
package desktoptest

import (
	"net"
	"os"
	"runtime"
	"testing"
)

func Run(m *testing.M) int {
	if runtime.GOOS == "linux" && os.Getenv("WAYLAND_DISPLAY") == "" && os.Getenv("DISPLAY") == "" {
		dir, err := os.MkdirTemp("", "desktop-test-")
		if err != nil {
			panic(err)
		}
		defer os.Remove(dir)
		socket, err := net.Listen("unix", dir+"/wayland-test")
		if err != nil {
			panic(err)
		}
		defer socket.Close()
		go func() {
			for {
				c, err := socket.Accept()
				if err != nil {
					return
				}
				c.Close()
			}
		}()
		os.Setenv("WAYLAND_DISPLAY", dir+"/wayland-test")
	}
	return m.Run()
}

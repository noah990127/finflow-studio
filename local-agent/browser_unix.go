//go:build unix

package main

import (
	"os"
	"os/exec"
)

func hideBrowserConsole(_ *exec.Cmd)                  {}
func ownBrowserProcess(_ *os.Process) (func(), error) { return func() {}, nil }

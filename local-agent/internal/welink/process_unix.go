//go:build unix

package welink

import "os/exec"

func configureConsole(*exec.Cmd) {}

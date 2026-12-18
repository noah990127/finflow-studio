//go:build unix

package main

import "os/exec"

func hideBrowserConsole(_ *exec.Cmd) {}

//go:build !darwin && !windows && !linux

package welink

func interactiveDesktop() bool { return false }

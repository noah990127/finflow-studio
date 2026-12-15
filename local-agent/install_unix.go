//go:build unix

package main

import "os"

// Unix installs the currently running program. Windows ships a separately
// checksummed GUI-subsystem binary to avoid opening a terminal at sign-in.
func verifyLoginDigest(string) bool        { return true }
func removeHelper(path string) error       { return os.Remove(path) }
func replaceHelper(tmp, dest string) error { return replace(tmp, dest) }

//go:build !windows

package main

import "context"

func sharingViolation(error) bool { return false }
func (s store) commitInstall(context.Context, string, bool) (bool, error) {
	return false, errInstallation
}
func checkUpdate(string) error                                     { return errInstallation }
func startUpdater(context.Context, *worker) updateQueue            { return updateQueue{} }
func (s store) commitUpdate(context.Context, string, string) error { return errInstallation }

func setupFileCode(error) int { return 0 }

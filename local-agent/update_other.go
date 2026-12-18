//go:build !windows

package main

import "context"

func checkUpdate(string) error                                     { return errInstallation }
func startUpdater(context.Context, *worker) updateQueue            { return updateQueue{} }
func (s store) commitUpdate(context.Context, string, string) error { return errInstallation }

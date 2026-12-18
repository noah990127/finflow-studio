package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"time"
)

// Move one complete runtime at a time, on the same volume. Keep the original
// available until the new login worker has acquired its lock and announced
// itself. A failed restoration must retain the recovery directory.
type runtimeSwap struct {
	app, stage, previous string
}

func (r runtimeSwap) install() error {
	if err := os.Rename(r.app, r.previous); err != nil {
		return err
	}
	if err := os.Rename(r.stage, r.app); err != nil {
		return errors.Join(err, os.Rename(r.previous, r.app))
	}
	return nil
}

func (r runtimeSwap) restore() error {
	if err := os.Rename(r.app, r.stage); err != nil {
		return err
	}
	if err := os.Rename(r.previous, r.app); err != nil {
		return errors.Join(err, os.Rename(r.stage, r.app))
	}
	return nil
}

// The background worker and installer race to rename the same offer. Only
// one can win. Never time out a successful handoff or stop a worker by PID.
func awaitHandoff(ctx context.Context, root string) bool {
	ready, commit := filepath.Join(root, "ready"), filepath.Join(root, "commit")
	f, err := os.OpenFile(ready, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return false
	}
	if f.Close() != nil {
		return false
	}
	accepted := filepath.Join(root, "accepted")
	for ctx.Err() == nil {
		if private(commit, false) {
			return os.Rename(commit, accepted) == nil
		}
		wait(ctx, 200*time.Millisecond, nil)
	}
	if os.Remove(ready) == nil {
		return false
	}
	return os.Rename(commit, accepted) == nil
}

func (s store) waitForLock(ctx context.Context) (*os.File, error) {
	for ctx.Err() == nil {
		lock, err := s.lock()
		if !errors.Is(err, errLocked) {
			return lock, err
		}
		wait(ctx, 100*time.Millisecond, nil)
	}
	return nil, ctx.Err()
}

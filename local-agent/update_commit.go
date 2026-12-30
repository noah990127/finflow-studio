package main

import (
	"context"
	"errors"
	"os"
	"time"
)

// Move one complete runtime at a time, on the same volume. Keep the original
// available until the new login worker has acquired its lock and announced
// itself. A failed restoration must retain the recovery directory.
type runtimeSwap struct {
	app, stage, previous string
}

// A process can have released device.lock while Windows is still unmapping
// its executable. Only sharing errors are retried, with a bounded delay.
func retrySharing(attempt func() error, busy func(error) bool, budget time.Duration) error {
	end := time.Now().Add(budget)
	delay := 50 * time.Millisecond
	for {
		err := attempt()
		if err == nil || !busy(err) {
			return err
		}
		remaining := time.Until(end)
		if remaining <= 0 {
			return errors.Join(errFilesBusy, err)
		}
		time.Sleep(min(remaining, delay))
		delay = min(time.Second, 2*delay)
	}
}

func moveRuntime(from, to string) error {
	var identity os.FileInfo
	return retrySharing(func() error {
		info, err := os.Lstat(from)
		if err != nil {
			return err
		}
		if !info.IsDir() || !private(from, true) || (identity != nil && !os.SameFile(identity, info)) {
			return errInstallation
		}
		if identity == nil {
			// Windows FileInfo may resolve its file ID lazily. Pin the ID
			// before the first move, not after another process changes it.
			if !os.SameFile(info, info) {
				return errInstallation
			}
			identity = info
		}
		if _, err := os.Lstat(to); !os.IsNotExist(err) {
			if err != nil {
				return err
			}
			return errInstallation
		}
		return os.Rename(from, to)
	}, sharingViolation, 12*time.Second)
}

func (r runtimeSwap) install() error {
	if err := moveRuntime(r.app, r.previous); err != nil {
		return err
	}
	if err := moveRuntime(r.stage, r.app); err != nil {
		if undo := moveRuntime(r.previous, r.app); undo != nil {
			return errors.Join(errRecovery, err, undo)
		}
		return err
	}
	return nil
}

func (r runtimeSwap) restore() error {
	if err := moveRuntime(r.app, r.stage); err != nil {
		return err
	}
	if err := moveRuntime(r.previous, r.app); err != nil {
		return errors.Join(err, moveRuntime(r.stage, r.app))
	}
	return nil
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

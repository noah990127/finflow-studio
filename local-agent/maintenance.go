package main

import (
	"context"
	"errors"
	"os"
	"time"
)

var errFilesBusy = errors.New("程序文件仍被占用")
var errRecovery = errors.New("未能完整恢复旧版本，已保留恢复目录")
var errProfile = errors.New("设备配对或工作台地址不匹配")
var errApproval = errors.New("更新需要本人确认")

// Both the user-confirmed installer and the authenticated update path arrive
// here only after preflight. Removing the running marker cancels even a busy
// worker, including earlier versions. Never signal a PID or interrupt a
// foreground owner. A new worker cannot claim the lock during the swap.
func (s store) installLock(ctx context.Context, confirmed bool) (*os.File, bool, error) {
	if err := ctx.Err(); err != nil {
		return nil, false, err
	}
	lock, err := s.lock()
	if !errors.Is(err, errLocked) || !private(s.marker(), false) {
		return lock, false, err
	}
	if !confirmed {
		return nil, false, errApproval
	}
	if err := os.Remove(s.marker()); err != nil {
		return nil, false, errLocked
	}
	// From the stop request onward, allow teardown to finish even if the parent
	// is cancelled. This budget covers closing child handles, not finishing jobs.
	until, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	lock, err = s.waitForLock(until)
	if errors.Is(err, context.DeadlineExceeded) {
		err = errLocked
	}
	return lock, true, err
}

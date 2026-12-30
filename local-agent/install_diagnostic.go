package main

import (
	"errors"
	"fmt"
	"syscall"
)

var errHelperExit = errors.New("登录助手未在限定时间内退出")

type setupError struct {
	phase string
	cause error
}

func (e *setupError) Error() string { return e.phase }
func (e *setupError) Unwrap() error { return e.cause }

func phaseError(phase string, err error) error {
	if err == nil {
		return nil
	}
	return &setupError{phase, err}
}

// NSIS only receives fixed operation names and a numeric operating system code.
// An error string can contain credentials, user names and absolute paths.
func installDiagnostic(err error) string {
	phase := "PREPARE"
	var op *setupError
	if errors.As(err, &op) {
		phase = op.phase
	}
	if errors.Is(err, errRecovery) {
		phase = "RECOVERY"
	}
	if errors.Is(err, errNoLaunch) {
		phase = "START_HELPER"
	}
	var errno syscall.Errno
	errors.As(err, &errno)
	return fmt.Sprintf("%s/%d", phase, uint32(errno))
}

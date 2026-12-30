package main

import (
	"os"
	"os/exec"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

func hideBrowserConsole(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: 0x08000000} // CREATE_NO_WINDOW
}

// Only the desktop browser subprocess belongs to this anonymous job. The
// helper, the user's browser and any other pre-existing processes stay out.
// Windows 10/11 nest this job inside an existing launcher job if necessary.
func ownBrowserProcess(p *os.Process) (func(), error) {
	job, err := windows.CreateJobObject(nil, nil)
	if err != nil {
		return nil, err
	}
	var limits windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION
	limits.BasicLimitInformation.LimitFlags = windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
	if _, err = windows.SetInformationJobObject(job, windows.JobObjectExtendedLimitInformation,
		uintptr(unsafe.Pointer(&limits)), uint32(unsafe.Sizeof(limits))); err == nil {
		var assignErr error
		err = p.WithHandle(func(h uintptr) {
			assignErr = windows.AssignProcessToJobObject(job, windows.Handle(h))
		})
		if err == nil {
			err = assignErr
		}
	}
	if err != nil {
		windows.CloseHandle(job)
		return nil, err
	}
	// The job handle is not inheritable. Windows also closes it on an
	// unexpected helper exit. Normally Python has already closed its browser
	// gracefully by the time Wait returns. Reap only surviving descendants.
	return func() {
		defer windows.CloseHandle(job)
		_ = windows.TerminateJobObject(job, 1)
		// Termination can return while Chromium DLLs are still mapped. Delay
		// the file switch briefly, without hanging shutdown on a stuck driver.
		until := time.Now().Add(1500 * time.Millisecond)
		for time.Now().Before(until) {
			// JOBOBJECT_BASIC_ACCOUNTING_INFORMATION (WinNT.h).
			var info struct {
				times                                 [4]int64
				pageFaults, total, active, terminated uint32
			}
			if windows.QueryInformationJobObject(job, windows.JobObjectBasicAccountingInformation,
				uintptr(unsafe.Pointer(&info)), uint32(unsafe.Sizeof(info)), nil) != nil || info.active == 0 {
				return
			}
			time.Sleep(25 * time.Millisecond)
		}
	}, nil
}

package welink

import (
	"golang.org/x/sys/windows"
	"os"
)

func interactiveDesktop() bool {
	var session uint32
	if windows.ProcessIdToSessionId(uint32(os.Getpid()), &session) != nil || session == 0 {
		return false
	}
	sid, err := windows.CreateWellKnownSid(windows.WinInteractiveSid)
	if err != nil {
		return false
	}
	ok, err := windows.Token(0).IsMember(sid)
	return err == nil && ok
}

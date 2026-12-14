package welink

import (
	"os"

	"golang.org/x/sys/windows"
)

const exportFlags = os.O_RDONLY

// Windows user isolation comes from the ACL of the private profile directory.
func personalExport(f *os.File, _ os.FileInfo) bool {
	var info windows.ByHandleFileInformation
	return windows.GetFileInformationByHandle(windows.Handle(f.Fd()), &info) == nil && info.NumberOfLinks == 1
}

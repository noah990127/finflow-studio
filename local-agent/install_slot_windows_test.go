package main

import (
	"errors"
	"golang.org/x/sys/windows"
	"os"
	"path/filepath"
	"testing"
)

// This uses an actual non-delete-sharing Win32 directory handle. Run under
// an ordinary test user. Only the private t.TempDir() is affected.
func TestWindowsStagingHandleHeldThroughoutInstall(t *testing.T) {
	base := t.TempDir()
	tx := nextInstall(t, base, "locked")
	stage := tx.stage
	path, err := windows.UTF16PtrFromString(stage)
	if err != nil {
		t.Fatal(err)
	}
	h, err := windows.CreateFile(path, windows.FILE_LIST_DIRECTORY|windows.FILE_READ_ATTRIBUTES,
		windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE, nil, windows.OPEN_EXISTING,
		windows.FILE_FLAG_BACKUP_SEMANTICS, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer windows.CloseHandle(h)
	checked := false
	tx.verify = func(dir string) error {
		checked = dir != stage && markedRuntime(dir)
		assertRelease(t, dir, "locked")
		return nil
	}
	if err := tx.switchRuntime(); err != nil || !checked {
		t.Fatal("locked candidate was not recopied and checked", err)
	}
	assertRelease(t, tx.app, "locked")
	assertRelease(t, stage, "locked")
	if err := tx.rollback(); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Lstat(filepath.Join(base, "app")); !os.IsNotExist(err) {
		t.Fatal("rollback left candidate active")
	}
}

func TestWindowsInstallExitDiagnostics(t *testing.T) {
	for _, item := range []struct {
		err  error
		code int
	}{
		{windows.ERROR_ACCESS_DENIED, 28}, {windows.ERROR_WRITE_PROTECT, 28},
		{windows.ERROR_SHARING_VIOLATION, 22}, {windows.ERROR_LOCK_VIOLATION, 22},
		{windows.ERROR_HANDLE_DISK_FULL, 29}, {windows.ERROR_DISK_FULL, 29},
	} {
		err := phaseError("SWITCH_RUNTIME", errors.Join(errFilesBusy, item.err))
		if installExit(err) != item.code {
			t.Errorf("%v got %d", item.err, installExit(err))
		}
	}
}

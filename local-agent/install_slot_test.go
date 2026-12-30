package main

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
)

func releaseTree(t *testing.T, base, name, version string) string {
	t.Helper()
	root := filepath.Join(base, name)
	if err := os.MkdirAll(filepath.Join(root, "python"), 0700); err != nil {
		t.Fatal(err)
	}
	for path, content := range map[string]string{"databuddy.desktop": "Databuddy desktop x64\r\n", "local-agent.exe": version, "python/python.exe": "engine-" + version, "runtime.json": version} {
		if err := os.WriteFile(filepath.Join(root, path), []byte(content), 0600); err != nil {
			t.Fatal(err)
		}
	}
	return root
}
func assertRelease(t *testing.T, path, version string) {
	t.Helper()
	for part, want := range map[string]string{"local-agent.exe": version, "python/python.exe": "engine-" + version} {
		if data, err := os.ReadFile(filepath.Join(path, part)); err != nil || string(data) != want {
			t.Fatalf("wrong %s, %q %v", path, data, err)
		}
	}
}
func moveExcept(held string) func(string, string) error {
	return func(from, to string) error {
		if from == held {
			return errors.Join(errFilesBusy, syscall.Errno(32))
		}
		return moveRuntime(from, to)
	}
}
func nextInstall(t *testing.T, base, name string) *installation {
	t.Helper()
	stage := releaseTree(t, base, name+".tmp", name)
	tx, err := prepareInstall(base, stage)
	if err != nil {
		t.Fatal(err)
	}
	return tx
}
func TestPersistentOldLockSwitchesBothWaysAndKeepsOriginal(t *testing.T) {
	base := t.TempDir()
	a := releaseTree(t, base, "app", "a")
	b := alternateApp(a)
	if err := os.WriteFile(filepath.Join(base, "device.dat"), []byte("private"), 0600); err != nil {
		t.Fatal(err)
	}
	for _, step := range []struct{ old, new, previous, next string }{{a, b, "a", "b"}, {b, a, "b", "c"}} {
		tx := nextInstall(t, base, step.next)
		if err := tx.switchWith(moveExcept(step.old)); err != nil {
			t.Fatal(err)
		}
		if current, err := activeApp(base); err != nil || current != step.new || tx.app != current {
			t.Fatal(current, err)
		}
		tx.retire()
		assertRelease(t, step.old, step.previous)
		assertRelease(t, step.new, step.next)
	}
	tx := nextInstall(t, base, "d")
	if err := tx.switchRuntime(); err != nil {
		t.Fatal(err)
	}
	tx.retire()
	assertRelease(t, a, "d")
	if _, err := os.Lstat(b); !os.IsNotExist(err) {
		t.Fatal("unused slot not retired")
	}
	if data, err := os.ReadFile(filepath.Join(base, "device.dat")); err != nil || string(data) != "private" {
		t.Fatal("private state changed")
	}
}
func TestLockedSlotRollbackRestoresActiveAndInactive(t *testing.T) {
	base := t.TempDir()
	a := releaseTree(t, base, "app", "a")
	b := releaseTree(t, base, "app-b", "b")
	if err := selectSlot(a, b); err != nil {
		t.Fatal(err)
	}
	tx := nextInstall(t, base, "c")
	if err := tx.switchWith(moveExcept(b)); err != nil {
		t.Fatal(err)
	}
	assertRelease(t, a, "c")
	if err := tx.rollback(); err != nil {
		t.Fatal(err)
	}
	if current, err := activeApp(base); err != nil || current != b {
		t.Fatal(current, err)
	}
	assertRelease(t, a, "a")
	assertRelease(t, b, "b")
	assertRelease(t, tx.stage, "c")
}
func TestFailedCandidateNeverOverwritesPreviousInactive(t *testing.T) {
	base := t.TempDir()
	a := releaseTree(t, base, "app", "a")
	b := releaseTree(t, base, "app-b", "b")
	if err := selectSlot(a, b); err != nil {
		t.Fatal(err)
	}
	tx := nextInstall(t, base, "c")
	err := tx.switchWith(func(from, to string) error {
		if from == tx.stage {
			return errInstallation
		}
		return moveExcept(b)(from, to)
	})
	if !errors.Is(err, errInstallation) || installExit(err) != 31 {
		t.Fatal(err)
	}
	assertRelease(t, a, "a")
	assertRelease(t, b, "b")
	if current, err := activeApp(base); err != nil || current != b {
		t.Fatal(current, err)
	}
}
func TestLockedStageRecheckedWithPrivateCopyOrRestored(t *testing.T) {
	for _, fresh := range []bool{true, false} {
		for _, valid := range []bool{true, false} {
			base := t.TempDir()
			app := filepath.Join(base, "app")
			if !fresh {
				releaseTree(t, base, "app", "original")
			}
			tx := nextInstall(t, base, "staged")
			held := tx.stage
			checked := false
			tx.verify = func(dir string) error {
				if dir == held || !markedRuntime(dir) {
					t.Fatal(dir)
				}
				assertRelease(t, dir, "staged")
				checked = true
				if !valid {
					return errInstallation
				}
				return nil
			}
			err := tx.switchWith(moveExcept(held))
			if !checked || (err == nil) != valid {
				t.Fatal(fresh, valid, err)
			}
			if valid {
				assertRelease(t, app, "staged")
				if err := tx.rollback(); err != nil {
					t.Fatal(err)
				}
			}
			if fresh {
				if _, err := os.Lstat(app); !os.IsNotExist(err) {
					t.Fatal("residual release")
				}
			} else {
				assertRelease(t, app, "original")
			}
			assertRelease(t, held, "staged")
			if remains, _ := filepath.Glob(filepath.Join(base, "ns-copy-*.tmp")); len(remains) != 0 {
				t.Fatal("leaked candidate", remains)
			}
		}
	}
}
func TestSlotRejectsUnownedFoldersAndUntrustedPaths(t *testing.T) {
	base := t.TempDir()
	app := releaseTree(t, base, "app", "old")
	// Even a preexisting marker is insufficient before our first switch.
	alt := releaseTree(t, base, "app-b", "foreign")
	tx := nextInstall(t, base, "new")
	if err := tx.switchWith(moveExcept(app)); err == nil {
		t.Fatal("overwrote unmanaged alternate")
	}
	assertRelease(t, alt, "foreign")
	for _, value := range []string{"", "../app", "APP", "app\n", "app-b\x00", "D:\\", "app-a", "..", "app/"} {
		if err := os.WriteFile(filepath.Join(base, slotFile), []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := activeApp(base); err == nil {
			t.Fatal("accepted invalid slot", value)
		}
		if _, err := prepareInstall(base, tx.stage); err == nil {
			t.Fatal("ignored pointer")
		}
	}
	assertRelease(t, app, "old")
}
func TestFallbackCopyRefusesLink(t *testing.T) {
	base := t.TempDir()
	stage := releaseTree(t, base, "setup.tmp", "new")
	dst := filepath.Join(base, "copy.tmp")
	if err := os.Mkdir(dst, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(stage, "local-agent.exe"), filepath.Join(stage, "unsafe")); err != nil {
		t.Skip("fixture symlinks not available")
	}
	if err := copyStage(stage, dst); err == nil {
		t.Fatal("followed unexpected link")
	}
}
func TestSanitizedInstallError(t *testing.T) {
	cause := &os.PathError{Op: "rename", Path: "sensitive-account", Err: syscall.Errno(32)}
	err := phaseError("MOVE_OLD", errors.Join(errFilesBusy, cause))
	if installExit(err) != 22 || installDiagnostic(err) != "MOVE_OLD/32" || strings.Contains(err.Error(), "sensitive") {
		t.Fatal(err)
	}
	if installExit(errors.Join(err, errRecovery)) != 26 || installDiagnostic(errors.Join(err, errRecovery)) != "RECOVERY/32" {
		t.Fatal("lost recovery precedence")
	}
	if installExit(errHelperExit) != 30 {
		t.Fatal("timeout confused with file lock")
	}
}

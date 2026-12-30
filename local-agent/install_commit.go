package main

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
)

// The manual and unattended installer use the same directory transaction.
// The login executable and encrypted profile are committed by its caller.
type installation struct {
	runtimeSwap
	backup   string
	existing bool
	oldSlot  string
	parked   bool
	copied   bool
	verify   func(string) error
}

func markedRuntime(dir string) bool {
	if !private(dir, true) || !private(filepath.Join(dir, "databuddy.desktop"), false) {
		return false
	}
	b, err := readLimited(filepath.Join(dir, "databuddy.desktop"), 64)
	return err == nil && strings.TrimSpace(string(b)) == "Databuddy desktop x64"
}

func prepareInstall(base, stage string) (*installation, error) {
	// NSIS GetTempFileName creates a direct .tmp child on the same volume.
	if !filepath.IsAbs(base) || !strings.EqualFold(filepath.Dir(stage), base) ||
		!strings.EqualFold(filepath.Ext(stage), ".tmp") || !private(base, true) || !markedRuntime(stage) {
		return nil, errInstallation
	}
	app, err := activeApp(base)
	if err != nil {
		return nil, err
	}
	_, err = os.Lstat(app)
	existing := !os.IsNotExist(err)
	if existing && (err != nil || !markedRuntime(app)) {
		return nil, errInstallation
	}
	backup, err := os.MkdirTemp(base, ".previous-")
	if err != nil {
		return nil, err
	}
	return &installation{runtimeSwap: runtimeSwap{app, stage, filepath.Join(backup, "app")}, backup: backup, existing: existing}, nil
}

func (tx *installation) switchRuntime() error {
	return tx.switchWith(moveRuntime)
}

func (tx *installation) switchWith(move func(string, string) error) error {
	if !tx.existing {
		return tx.placeStage(tx.app, move)
	}
	if err := move(tx.app, tx.previous); err != nil {
		if errors.Is(err, errFilesBusy) {
			return tx.switchSlot(move)
		}
		return phaseError("MOVE_OLD", err)
	}
	if err := tx.placeStage(tx.app, move); err != nil {
		if undo := move(tx.previous, tx.app); undo != nil {
			return phaseError("RECOVERY", errors.Join(errRecovery, err, undo))
		}
		return err
	}
	return nil
}

func (tx *installation) rollback() (failure error) {
	defer func() {
		// A clone is not known to NSIS. Only delete our own staging tree after
		// successful rollback. Retain all material on failed recovery.
		if failure == nil && tx.copied && markedRuntime(tx.stage) {
			_ = os.RemoveAll(tx.stage)
		}
	}()
	if tx.oldSlot != "" {
		// Restore the original pointer first. Even a locked candidate can no
		// longer be selected by a new launch once the old slot is active.
		if err := selectSlot(tx.app, tx.oldSlot); err != nil {
			return err
		}
		if err := moveRuntime(tx.app, tx.stage); err != nil {
			return err
		}
		if tx.parked {
			return moveRuntime(tx.previous, tx.app)
		}
		return nil
	}
	if tx.existing {
		return tx.restore()
	}
	return moveRuntime(tx.app, tx.stage)
}

// Never mark a rollback directory for deletion until the new version is healthy.
// A scanner holding the old files can delay reclamation without breaking setup.
func (tx *installation) retire() {
	// A prior side-by-side release may have left an occupied inactive slot.
	// Only reclaim it after another successful activation, never delete in place.
	if tx.oldSlot == "" && private(filepath.Join(filepath.Dir(tx.app), slotFile), false) {
		inactive := alternateApp(tx.app)
		if current, err := activeApp(filepath.Dir(tx.app)); err == nil && current == tx.app && markedRuntime(inactive) {
			_ = os.Rename(inactive, filepath.Join(tx.backup, "inactive"))
		}
	}
	if os.RemoveAll(tx.backup) != nil && private(tx.backup, true) {
		f, err := os.OpenFile(filepath.Join(tx.backup, ".retired"), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err == nil {
			f.Close()
		}
	}
}

func cleanRetired(base string) {
	entries, _ := os.ReadDir(base)
	for _, entry := range entries {
		if !entry.IsDir() || !strings.HasPrefix(entry.Name(), ".previous-") {
			continue
		}
		dir := filepath.Join(base, entry.Name())
		if private(dir, true) && private(filepath.Join(dir, ".retired"), false) {
			_ = os.RemoveAll(dir)
		}
	}
}

// Numeric interface to NSIS. No filenames, enterprise identifiers or credentials
// are included in the status file or displayed as untrusted installer output.
func installExit(err error) int {
	switch {
	case errors.Is(err, errRecovery):
		return 26
	case errors.Is(err, errApproval):
		return 25
	case errors.Is(err, errLocked):
		return 21
	case errors.Is(err, errHelperExit):
		return 30
	case setupFileCode(err) != 0:
		return setupFileCode(err)
	case errors.Is(err, errFilesBusy) || sharingViolation(err):
		return 22
	case errors.Is(err, errProfile) || errors.Is(err, errEnterprise) ||
		errors.Is(err, errChanged) || errors.Is(err, errNoConsent):
		return 23
	case errors.Is(err, errNoLaunch):
		return 24
	default:
		var phase *setupError
		if errors.As(err, &phase) {
			return 31
		}
		return 1
	}
}

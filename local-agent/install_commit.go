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
	app := filepath.Join(base, "app")
	_, err := os.Lstat(app)
	existing := !os.IsNotExist(err)
	if existing && (err != nil || !markedRuntime(app)) {
		return nil, errInstallation
	}
	backup, err := os.MkdirTemp(base, ".previous-")
	if err != nil {
		return nil, err
	}
	return &installation{runtimeSwap{app, stage, filepath.Join(backup, "app")}, backup, existing}, nil
}

func (tx *installation) switchRuntime() error {
	if tx.existing {
		return tx.install()
	}
	return moveRuntime(tx.stage, tx.app)
}
func (tx *installation) rollback() error {
	if tx.existing {
		return tx.restore()
	}
	return moveRuntime(tx.app, tx.stage)
}

// Never mark a rollback directory for deletion until the new version is healthy.
// A scanner holding the old files can delay reclamation without breaking setup.
func (tx *installation) retire() {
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
	case errors.Is(err, errFilesBusy) || sharingViolation(err):
		return 22
	case errors.Is(err, errProfile) || errors.Is(err, errEnterprise) ||
		errors.Is(err, errChanged) || errors.Is(err, errNoConsent):
		return 23
	case errors.Is(err, errNoLaunch):
		return 24
	default:
		return 1
	}
}

package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"time"

	"databuddy/local-agent/internal/welink"
)

// Runs from NSIS's private plugin directory, outside BOTH runtime trees.
// Never call pause or stopAndLock from an unattended upgrade.
func (s store) commitUpdate(ctx context.Context, stage, root string) error {
	dest, err := loginDestination(s)
	dir := desktopDir(dest)
	if err != nil || !releasePattern.MatchString(updateStamp) || enterpriseDigest == "" || welink.CheckDesktop() != nil ||
		!strings.EqualFold(filepath.Dir(stage), dir) || !strings.EqualFold(filepath.Dir(root), dir) ||
		!strings.HasPrefix(filepath.Base(root), ".upgrade-") || !strings.EqualFold(filepath.Ext(stage), ".tmp") ||
		!private(root, true) || !private(stage, true) || !private(s.marker(), false) {
		return errInstallation
	}
	installer := filepath.Join(root, setupName)
	sum, err := readLimited(filepath.Join(stage, "installed.sha256"), 64)
	if err != nil || !installerHash.Match(sum) || !matchesFile(installer, string(sum)) ||
		signedStamp(installer) != updateStamp || !matchesFile(filepath.Join(stage, helperName), helperSHA256) {
		return errInstallation
	}
	if _, _, err := embeddedRuntime(stage); err != nil {
		return err
	}
	policy, err := enterpriseAt(filepath.Join(stage, "enterprise"), enterpriseDigest)
	if err != nil {
		return err
	}
	ca, err := policy.ca()
	if err != nil {
		return err
	}
	// Probe the new trust bundle without taking work or refreshing presence.
	first, err := s.load()
	if err != nil || !first.Enterprise || first.Server != studioOrigin {
		return errEnterprise
	}
	first.CA = ca
	api, err := newAPI(first, false)
	if err != nil {
		return err
	}
	defer api.client.CloseIdleConnections()
	current := func() bool {
		var release updateInfo
		return api.post(ctx, "/update", map[string]string{"target": updateTarget}, &release) == nil &&
			release.valid() && release.SHA256 == string(sum)
	}
	if !current() {
		return errRefused
	}
	// The signed candidate has passed its self-tests. Until the new login
	// worker reports back, this is only a target version.
	old, _ := readLimited(filepath.Join(dir, "app", "installed.sha256"), 64)
	report := updateReporter{api: api, installed: string(old)}
	report.send(ctx, "WAITING", string(sum), nil)
	until, cancel := context.WithTimeout(ctx, 15*time.Minute)
	defer cancel()
	if !awaitHandoff(until, root) {
		return errLocked
	}
	acquire, stop := context.WithTimeout(ctx, 15*time.Second)
	defer stop()
	lock, err := s.waitForLock(acquire)
	if err != nil {
		return err
	}
	// The user can disable startup or revoke pairing while staging.
	original, err := s.load()
	if err != nil || !original.Enterprise || !original.Unified || original.Pending != nil ||
		original.authorization() != first.authorization() || original.Server != studioOrigin ||
		original.Actor != first.Actor || checkLogin(original, dest) != nil {
		lock.Close()
		return errNoConsent
	}
	os.Unsetenv("DATABUDDY_AUTO_UPDATE")
	// Do not activate a version withdrawn while waiting for idle.
	if !current() {
		lock.Close()
		_ = launchBackground(dest)
		return errRefused
	}
	report.send(ctx, "INSTALLING", string(sum), nil)
	return s.activate(lock, dest, stage, original, ca)
}

func (s store) activate(lock *os.File, dest, stage string, original *device, ca []byte) (err error) {
	// All early failures release the lock before resuming the prior worker.
	resume := true
	defer func() {
		if lock != nil {
			lock.Close()
		}
		if resume {
			_ = launchBackground(dest)
		}
	}()
	dir := desktopDir(dest)
	backup, err := os.MkdirTemp(dir, ".previous-")
	if err != nil {
		return err
	}
	defer os.Remove(backup) // empty only
	saved := filepath.Join(backup, helperName)
	if err = os.Link(dest, saved); err != nil {
		return err
	}
	paths := runtimeSwap{filepath.Join(dir, "app"), stage, filepath.Join(backup, "app")}
	if err = paths.install(); err != nil {
		os.Remove(saved)
		return err
	}
	updated := *original
	updated.CA = ca
	changed, stateSaved := false, false
	defer func() {
		if err == nil {
			os.RemoveAll(backup)
			return
		}
		if lock == nil {
			return
		} // another worker now owns the grant
		if changed {
			if !matchesFile(saved, original.LoginDigest) || replaceHelper(saved, dest) != nil {
				resume = false
				err = errors.Join(err, errInstallation)
				return
			}
		} else {
			os.Remove(saved)
		}
		err = errors.Join(err, paths.restore())
		if stateSaved {
			err = errors.Join(err, s.save(original))
		}
	}()
	if err = checkSavedConnector(&updated); err != nil {
		return err
	}
	updated.LoginDigest, err = installCopy(filepath.Join(paths.app, helperName), dest, original.LoginDigest)
	if err != nil {
		return err
	}
	changed = true
	if err = s.save(&updated); err != nil {
		return err
	}
	stateSaved = true
	lock.Close()
	lock = nil
	resume = false
	if launchBackground(dest) == nil {
		for until := time.Now().Add(12 * time.Second); time.Now().Before(until); {
			time.Sleep(100 * time.Millisecond)
			if s.running() {
				return nil
			}
		}
	}
	// Never overwrite a new receipt, revoked grant or changed consent if the
	// worker started and exited or the user intervened during the health check.
	lock, err = s.lock()
	if err != nil {
		return errNoLaunch
	}
	current, loadErr := s.load()
	if loadErr != nil || current.authorization() != updated.authorization() ||
		current.LoginDigest != updated.LoginDigest || current.Pending != nil || current.LastSend != updated.LastSend ||
		!current.AutoStart || !current.Approved || current.LoginIssue == "revoked" {
		lock.Close()
		lock = nil
		return errNoLaunch
	}
	resume = true
	return errNoLaunch
}

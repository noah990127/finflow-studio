package main

import (
	"context"
	"os"
	"path/filepath"
	"strings"

	"databuddy/local-agent/internal/welink"
	"golang.org/x/sys/windows"
)

// Runs from NSIS's private plugin directory, outside BOTH runtime trees.
// A silent launch or a legacy auto-update environment flag alone grants nothing.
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
	if err := validateStage(stage, dir); err != nil {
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
	if err != nil || !first.Enterprise || !first.Unified || first.Server != studioOrigin || checkLogin(first, dest) != nil {
		return errEnterprise
	}
	first.CA = ca
	api, err := newAPI(first, false)
	if err != nil {
		return err
	}
	defer api.client.CloseIdleConnections()
	current := func() bool { return api.authorizedCommit(ctx, string(sum)) }
	if !current() {
		return errRefused
	}
	// The signed candidate has passed its self-tests. Until the new login
	// worker reports back, this is only a target version.
	app, err := activeApp(dir)
	if err != nil || !markedRuntime(app) {
		return errInstallation
	}
	old, _ := readLimited(filepath.Join(app, "installed.sha256"), 64)
	report := updateReporter{api: api, installed: string(old)}
	guard, err := (store{dir: filepath.Join(s.dir, "interactive-login")}).lock()
	if err != nil {
		return err
	}
	defer guard.Close()
	h := s.observeHelper(dest)
	if h != 0 {
		defer windows.CloseHandle(h)
	}
	report.send(ctx, "WAITING", string(sum), nil)
	// Only a verified, explicitly approved release may interrupt the old worker.
	// Even pre-consent helpers observe this cooperative cancellation marker.
	os.Unsetenv("DATABUDDY_AUTO_UPDATE")
	lock, running, err := s.installLock(ctx, true)
	if err != nil {
		return err
	}
	if !running {
		lock.Close()
		return errNoConsent
	}
	// The user can disable startup or revoke pairing while staging.
	original, err := s.load()
	if err != nil || !original.Enterprise || !original.Unified ||
		original.authorization() != first.authorization() || original.Server != studioOrigin ||
		original.Actor != first.Actor || checkLogin(original, dest) != nil {
		lock.Close()
		if err == nil && original.authorization() == first.authorization() && original.Actor == first.Actor && original.Server == first.Server {
			resumeExisting(dest, original)
		}
		return errNoConsent
	}
	// Do not activate a withdrawn or superseded release during shutdown.
	if !current() {
		lock.Close()
		resumeExisting(dest, original)
		return errRefused
	}
	report.send(ctx, "INSTALLING", string(sum), nil)
	return s.activate(lock, dest, stage, original, ca, true, h)
}

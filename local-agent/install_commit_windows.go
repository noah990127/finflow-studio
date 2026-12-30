package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"time"

	"golang.org/x/sys/windows"
)

// Only wait on a real handle whose executable is our per-user helper. The
// marker alone cannot identify a process. Never ask for termination rights.
func (s store) observeHelper(dest string) windows.Handle {
	data, err := readLimited(s.marker(), 16)
	pid, e := strconv.ParseUint(string(data), 10, 32)
	if err != nil || e != nil || pid == 0 {
		return 0
	}
	h, err := windows.OpenProcess(windows.SYNCHRONIZE|windows.PROCESS_QUERY_LIMITED_INFORMATION, false, uint32(pid))
	if err != nil {
		return 0
	}
	var buf [32768]uint16
	n := uint32(len(buf))
	if windows.QueryFullProcessImageName(h, 0, &buf[0], &n) != nil ||
		!strings.EqualFold(filepath.Clean(windows.UTF16ToString(buf[:n])), dest) {
		windows.CloseHandle(h)
		return 0
	}
	return h
}

func waitForHelperExit(h windows.Handle) error {
	if h == 0 {
		return nil
	} // file checks and bounded sharing retries still apply
	code, err := windows.WaitForSingleObject(h, 12000)
	if err != nil {
		return phaseError("WAIT_HELPER", err)
	}
	if code != windows.WAIT_OBJECT_0 {
		return phaseError("WAIT_HELPER", errors.Join(errHelperExit, windows.Errno(code)))
	}
	return nil
}

// Both setup paths run from a private NSIS temp directory, never from a
// directory that they may need to move or restore.
func validateStage(stage, dir string) error {
	if embeddedManifest == "" || !filepath.IsAbs(stage) || filepath.Clean(stage) != stage ||
		!strings.EqualFold(filepath.Dir(stage), dir) || !strings.EqualFold(filepath.Ext(stage), ".tmp") ||
		!private(dir, true) || !markedRuntime(stage) {
		return errInstallation
	}
	self, err := os.Executable()
	if err != nil || strings.EqualFold(filepath.Dir(self), stage) || strings.EqualFold(filepath.Dir(self), filepath.Join(dir, "app")) || strings.EqualFold(filepath.Dir(self), filepath.Join(dir, "app-b")) {
		return errInstallation
	}
	sum, err := fileDigest(self)
	if err != nil || !matchesFile(filepath.Join(stage, "local-agent.exe"), sum) ||
		!matchesFile(filepath.Join(stage, helperName), helperSHA256) {
		return errInstallation
	}
	if _, _, err := embeddedRuntime(stage); err != nil {
		return err
	}
	return nil
}

func (s store) commitInstall(ctx context.Context, stage string, confirmed bool) (bool, error) {
	dest, err := loginDestination(s)
	if err != nil {
		return false, err
	}
	dir := desktopDir(dest)
	if err := validateStage(stage, dir); err != nil {
		return false, phaseError("VERIFY_STAGE", err)
	}
	var ca []byte
	if enterpriseDigest != "" {
		policy, err := enterpriseAt(filepath.Join(stage, "enterprise"), enterpriseDigest)
		if err != nil {
			return false, err
		}
		ca, err = policy.ca()
		if err != nil {
			return false, err
		}
	}
	cleanRetired(dir)
	// Reject unrelated folders and a different workbench before asking a
	// live helper to exit. Re-read the protected profile under lock below.
	app, err := activeApp(dir)
	if err != nil {
		return false, phaseError("PREPARE", err)
	}
	if _, e := os.Lstat(app); !os.IsNotExist(e) && !markedRuntime(app) {
		return false, errInstallation
	}
	first, err := s.load()
	if err != nil && !errors.Is(err, errNotPaired) {
		return false, errProfile
	}
	if first != nil && !confirmed {
		return false, errApproval
	}
	if first != nil && !compatibleProfile(first) {
		return false, errProfile
	}
	guard, err := (store{dir: filepath.Join(s.dir, "interactive-login")}).lock()
	if err != nil {
		return false, err
	}
	defer guard.Close()
	// A removed startup entry or unowned login binary cannot be restored
	// safely. Detect it before cancelling any work.
	if first != nil && s.running() && checkLogin(first, dest) != nil {
		return false, errNoConsent
	}
	h := s.observeHelper(dest)
	if h != 0 {
		defer windows.CloseHandle(h)
	}
	lock, running, err := s.installLock(ctx, confirmed)
	if err != nil {
		return false, err
	}
	original, err := s.load()
	if (err != nil && !errors.Is(err, errNotPaired)) || (original == nil) != (first == nil) ||
		(original != nil && (!compatibleProfile(original) || original.authorization() != first.authorization() ||
			original.Actor != first.Actor || original.Server != first.Server)) {
		lock.Close()
		return false, errProfile
	}
	if original == nil && running {
		lock.Close()
		return false, errNoConsent
	}
	// Preserve any SEND receipt written before cancellation. The restarted worker
	// reconciles this exact lease before it asks for another job.
	return original != nil, s.activate(lock, dest, stage, original, ca, running, h)
}

func compatibleProfile(d *device) bool {
	return (!d.Enterprise || enterpriseDigest != "") &&
		(studioOrigin == "" || strings.TrimSuffix(d.Server, "/") == studioOrigin)
}

func resumeExisting(dest string, d *device) {
	if d != nil && d.LoginIssue != "revoked" && checkLogin(d, dest) == nil {
		_ = launchBackground(dest)
	}
}

func keepLoginBackup(dest, saved string, d *device) (bool, error) {
	if _, err := os.Lstat(dest); os.IsNotExist(err) {
		return false, nil
	}
	if !installed(d, dest) {
		return false, errInstallation
	}
	// An enterprise filesystem may forbid executable hard links. A private,
	// exclusive copy is valid only when it matches the stored grant exactly.
	err := os.Link(dest, saved)
	if err != nil {
		if _, statErr := os.Lstat(saved); !os.IsNotExist(statErr) {
			return false, err
		}
		info, statErr := os.Lstat(dest)
		if statErr != nil {
			return false, statErr
		}
		if err = exclusiveCopy(dest, saved, info); err != nil {
			return false, err
		}
	}
	if !matchesFile(saved, d.LoginDigest) || !installed(d, dest) {
		return false, errInstallation
	}
	return true, nil
}

// Caller transfers ownership of device.lock. Both full installation and
// confirmed upgrade keep it through the directory, helper and DPAPI writes.
func (s store) activate(lock *os.File, dest, stage string, original *device, ca []byte, restart bool, h windows.Handle) (err error) {
	resume := restart
	defer func() {
		if lock != nil {
			lock.Close()
		}
		if resume && !errors.Is(err, errRecovery) {
			resumeExisting(dest, original)
		}
	}()
	if restart {
		if original == nil || checkLogin(original, dest) != nil {
			return errNoConsent
		}
		if err = waitForHelperExit(h); err != nil {
			return err
		}
	}
	tx, err := prepareInstall(desktopDir(dest), stage)
	if err != nil {
		return phaseError("PREPARE", err)
	}
	tx.verify = func(clone string) error {
		if err := validateStage(clone, desktopDir(dest)); err != nil {
			return err
		}
		if enterpriseDigest != "" {
			if _, err := enterpriseAt(filepath.Join(clone, "enterprise"), enterpriseDigest); err != nil {
				return err
			}
		}
		return nil
	}
	defer os.Remove(tx.backup) // only if empty
	saved := filepath.Join(tx.backup, helperName)
	var backed, changed, stateSaved, switched bool
	updateLogin := original != nil && original.Unified && original.Approved && original.AutoStart
	var updated device
	if original != nil {
		updated = *original
	}
	defer func() {
		if err == nil {
			tx.retire()
			return
		}
		if lock == nil {
			return
		} // another owner or a changed grant: preserve both copies
		if changed {
			if !installed(&updated, dest) {
				err = errors.Join(err, errRecovery)
				return
			}
			if backed {
				if !matchesFile(saved, original.LoginDigest) || replaceHelper(saved, dest) != nil {
					err = errors.Join(err, errRecovery)
					return
				}
			} else if removeHelper(dest) != nil {
				err = errors.Join(err, errRecovery)
				return
			}
		} else if backed {
			_ = os.Remove(saved)
		}
		if switched {
			if e := tx.rollback(); e != nil {
				err = errors.Join(err, errRecovery, e)
				return
			}
		}
		if stateSaved {
			if e := s.save(original); e != nil {
				err = errors.Join(err, errRecovery, e)
			}
		}
	}()
	if updateLogin && (original.LoginDigest != helperSHA256 || !installed(original, dest)) {
		backed, err = keepLoginBackup(dest, saved, original)
		if err != nil {
			return phaseError("BACKUP_LOGIN", err)
		}
	}
	if err = tx.switchRuntime(); err != nil {
		return err
	}
	switched = true
	if original == nil {
		return nil
	} // fresh installation never creates credentials or enables startup
	if updated.Enterprise {
		if tx.oldSlot != "" {
			// A confirmed package can relocate its adapter between our two
			// private slots only. Reconstruct the exact previous authorization
			// before persisting the new path. Rollback uses the original profile.
			if err = tx.moveEnterpriseGrant(&updated); err != nil {
				return err
			}
		}
		updated.CA = ca
		if _, err = newAPI(&updated, false); err != nil {
			return errProfile
		}
	}
	if updated.Enterprise || restart {
		if err = checkSavedConnector(&updated); err != nil {
			return err
		}
	}
	if updateLogin && (backed || !installed(original, dest)) {
		updated.LoginDigest, err = installCopy(filepath.Join(tx.app, helperName), dest, original.LoginDigest)
		if err != nil {
			return phaseError("INSTALL_LOGIN", err)
		}
		changed = !backed || updated.LoginDigest != original.LoginDigest
	}
	if updated.Enterprise || updateLogin {
		if err = s.save(&updated); err != nil {
			return phaseError("SAVE_PROFILE", err)
		}
		stateSaved = true
	}
	if !restart {
		return nil
	}
	lock.Close()
	lock = nil
	resume = false
	if s.launchStable(dest) {
		return nil
	}
	// Never overwrite incoming activity, a revoked grant or changed consent.
	lock, err = s.lock()
	if err != nil {
		return errNoLaunch
	}
	current, e := s.load()
	if e != nil || current.authorization() != updated.authorization() || current.LoginDigest != updated.LoginDigest ||
		!reflect.DeepEqual(current.Pending, updated.Pending) || current.LastSend != updated.LastSend || !current.AutoStart || !current.Approved ||
		current.LoginIssue == "revoked" || current.Server != updated.Server || current.Actor != updated.Actor ||
		current.ConfigDigest != updated.ConfigDigest || current.ConfigPath != updated.ConfigPath {
		lock.Close()
		lock = nil
		return errNoLaunch
	}
	resume = true
	return errNoLaunch
}

// A transient marker (or one left by a competing launch) does not demonstrate
// health. Require the actual new process to retain the device lock and marker.
// Online confirmation is separate: it requires an authenticated new claim.
func (s store) launchStable(dest string) bool {
	p, err := startLoginProcess(dest)
	if err != nil {
		return false
	}
	defer p.Release()
	deadline := time.Now().Add(25 * time.Second)
	var since time.Time
	for time.Now().Before(deadline) {
		alive := false
		err = p.WithHandle(func(h uintptr) {
			result, e := windows.WaitForSingleObject(windows.Handle(h), 150)
			alive = e == nil && result == uint32(windows.WAIT_TIMEOUT)
		})
		if err != nil || !alive {
			return false
		}
		pid, e := readLimited(s.marker(), 16)
		if e != nil || string(pid) != strconv.Itoa(p.Pid) || !s.running() {
			since = time.Time{}
			continue
		}
		if since.IsZero() {
			since = time.Now()
		}
		if time.Since(since) >= 3*time.Second {
			return true
		}
	}
	return false
}

func (tx *installation) moveEnterpriseGrant(d *device) error {
	if !d.Enterprise || tx.oldSlot == "" || tx.app != alternateApp(tx.oldSlot) || d.Actor == "" ||
		d.ConfigPath != filepath.Join(tx.oldSlot, "enterprise", "policy.json") || d.Server != studioOrigin {
		return errProfile
	}
	p, err := enterprise()
	if err != nil || p.dir != filepath.Join(tx.app, "enterprise") {
		return errProfile
	}
	candidate, err := p.connector(context.Background(), d.Actor)
	if err != nil || !candidate.MatchesPreviousDesktopSlot(filepath.Join(tx.oldSlot, "enterprise", "adapter.exe"), d.ConfigDigest) {
		return errProfile
	}
	d.ConfigPath = filepath.Join(p.dir, "policy.json")
	d.ConfigDigest = candidate.ConfigDigest()
	return nil
}

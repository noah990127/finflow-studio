package main

import (
	"context"
	"math/rand/v2"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"databuddy/local-agent/internal/welink"
)

const setupName = "studio-update.exe"

func desktopDir(exe string) string {
	return filepath.Join(filepath.Dir(exe), "..", "Desktop")
}

func startUpdater(ctx context.Context, w *worker) updateQueue {
	if embeddedManifest != "" && w.d.Unified && (!w.login || !w.d.Enterprise || !w.d.AutoStart || updateStamp == "") {
		go (updateReporter{api: w.api}).status(ctx, "MANUAL")
		return updateQueue{}
	}
	if !w.login || !w.d.Enterprise || !w.d.Approved || !w.d.AutoStart || !w.d.Unified ||
		!releasePattern.MatchString(updateStamp) || w.d.Server != studioOrigin || welink.CheckDesktop() != nil {
		return updateQueue{}
	}
	exe, err := loginDestination(w.s)
	if err != nil {
		return updateQueue{}
	}
	dir := desktopDir(exe)
	sum, err := readLimited(filepath.Join(dir, "app", "installed.sha256"), 64)
	if err != nil || !installerHash.Match(sum) {
		go (updateReporter{api: w.api}).status(ctx, "SETUP_REQUIRED")
		return updateQueue{}
	}
	offers := make(chan string, 1)
	checks := make(chan struct{})
	go w.api.pollUpdates(ctx, offers, checks, dir, exe, string(sum))
	return updateQueue{offers: offers, checks: checks}
}

// Jitter both login and periodic checks to spread downloads across a fleet.
// A failed poll is independent of the normal queue and device heartbeat.
func (a *API) pollUpdates(ctx context.Context, offers chan string, checks <-chan struct{}, dir, exe, installed string) {
	r := updateReporter{api: a, installed: installed, events: make(chan updateSnapshot, 1)}
	go updateTray(ctx, r.events)
	r.status(ctx, "STARTED")
	delay := time.Minute + rand.N(4*time.Minute)
	ignored := ""
	for {
		manual := wait(ctx, delay, checks)
		if manual {
			ignored = ""
		}
		if ctx.Err() != nil {
			return
		}
		cleanupUpdates(dir)
		delay = 4*time.Hour + rand.N(2*time.Hour)
		var next updateInfo
		r.details = r.send(ctx, "CHECKING", "", nil)
		err := a.post(ctx, "/update", map[string]string{"target": updateTarget}, &next)
		if phase := checkPhase(next, err, installed, ignored); phase != "" {
			r.status(ctx, phase)
			continue
		}
		if r.stageUpdate(ctx, offers, dir, exe, next, manual) {
			ignored = next.SHA256
		}
	}
}

// Only delete known scratch files, never a recovery directory or user data.
func cleanupUpdates(dir string) {
	entries, _ := os.ReadDir(dir)
	for _, entry := range entries {
		if !entry.IsDir() || !strings.HasPrefix(entry.Name(), ".upgrade-") {
			continue
		}
		root := filepath.Join(dir, entry.Name())
		if !private(root, true) {
			continue
		}
		info, err := entry.Info()
		if err != nil || time.Since(info.ModTime()) < time.Minute {
			continue
		}
		for _, name := range []string{setupName, "commit", "ready", "accepted"} {
			os.Remove(filepath.Join(root, name))
		}
		os.Remove(root)
	}
}

// Return true only for an authenticated but incompatible release. Keep
// retrying transient failures, including a busy desktop and a failed self-test.
func (r updateReporter) stageUpdate(ctx context.Context, offers chan string, dir, exe string, next updateInfo, manual bool) bool {
	outcome := "INSTALL_FAILED"
	defer func() {
		if ctx.Err() == nil && outcome != "" {
			r.status(ctx, outcome)
		}
	}()
	root, err := os.MkdirTemp(dir, ".upgrade-")
	if err != nil {
		return false
	}
	path := filepath.Join(root, setupName)
	defer os.Remove(root)
	defer os.Remove(path)
	// Limit repeated full downloads if an upgrade rolls back and restarts
	// the previous helper. A different signed release is immediately eligible.
	attempt := filepath.Join(dir, "last-update-attempt")
	if deferDownload(attempt, next.SHA256, manual) {
		outcome = "DEFERRED"
		return false
	}
	if r.download(ctx, next, path) != nil {
		outcome = "DOWNLOAD_FAILED"
		return false
	}
	outcome = "VERIFY_FAILED"
	r.status(ctx, "VERIFYING")
	if tmp, err := os.CreateTemp(dir, ".attempt-"); err == nil {
		_, writeErr := tmp.WriteString(next.SHA256)
		if tmp.Close() == nil && writeErr == nil {
			_ = replace(tmp.Name(), attempt)
		}
		os.Remove(tmp.Name())
	}
	file, err := holdRelease(path)
	if err != nil {
		return false
	}
	defer file.Close()
	current, err := publisher(exe)
	if err != nil {
		return false
	}
	candidate, err := publisher(path)
	if err != nil || candidate != current || !matchesFile(path, next.SHA256) {
		return false
	}
	if !newer(updateStamp, signedStamp(path)) {
		outcome = "INCOMPATIBLE"
		return true
	}
	if ctx.Err() != nil || welink.CheckDesktop() != nil {
		return false
	}
	// No CommandContext: after a successful handoff the parent exits, but
	// the independent installer must finish committing or rolling back.
	outcome = "INSTALL_FAILED"
	r.send(ctx, "PREPARING", next.SHA256, nil)
	cmd := exec.Command(path, "/S")
	cmd.Dir = root
	hideBrowserConsole(cmd)
	cmd.Env = append(os.Environ(), "DATABUDDY_AUTO_UPDATE=1")
	if cmd.Start() != nil {
		return false
	}
	select {
	case <-offers:
	default:
	}
	offers <- root
	started := time.Now()
	r.waitForInstaller(cmd, root)
	if private(filepath.Join(root, "accepted"), false) {
		outcome = "" // the independent installer now owns the handoff
	} else if time.Since(started) >= 15*time.Minute {
		outcome = "DEFERRED"
	}
	os.Remove(filepath.Join(root, "ready"))
	return false
}

// The candidate owns the WAITING report on the server. Mirror its private
// handoff marker on the tray without blocking the claim loop.
func (r updateReporter) waitForInstaller(cmd *exec.Cmd, root string) {
	done := make(chan struct{})
	go func() { _ = cmd.Wait(); close(done) }()
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-done:
			return
		case <-ticker.C:
			if private(filepath.Join(root, "ready"), false) {
				r.publish(updateSnapshot{Online: true, Update: &updateDisplay{Phase: "WAITING", Version: version, ReportedAt: time.Now()}})
				<-done
				return
			}
		}
	}
}

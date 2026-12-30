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
	app, err := activeApp(dir)
	if err != nil {
		go (updateReporter{api: w.api}).status(ctx, "SETUP_REQUIRED")
		return updateQueue{}
	}
	sum, err := readLimited(filepath.Join(app, "installed.sha256"), 64)
	if err != nil || !installerHash.Match(sum) {
		go (updateReporter{api: w.api}).status(ctx, "SETUP_REQUIRED")
		return updateQueue{}
	}
	checks := make(chan struct{})
	go w.api.pollUpdates(ctx, checks, dir, exe, string(sum))
	return updateQueue{checks: checks}
}

// Jitter both login and periodic checks to spread requests across a fleet.
// A failed poll is independent of the normal queue and device heartbeat.
func (a *API) pollUpdates(ctx context.Context, checks <-chan struct{}, dir, exe, installed string) {
	r := updateReporter{api: a, installed: installed, events: make(chan updateSnapshot, 1)}
	go updateTray(ctx, r.events, a)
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
		next, ok := r.checkOffer(ctx, ignored)
		if ok && r.stageUpdate(ctx, dir, exe, next) {
			ignored = next.SHA256
		}
	}
}

// Only delete known scratch files, never a recovery directory or user data.
func cleanupUpdates(dir string) {
	cleanRetired(dir)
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
// failure reports visible. Another attempt requires a new confirmation.
func (r updateReporter) stageUpdate(ctx context.Context, dir, exe string, next updateInfo) bool {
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
	if r.download(ctx, next, path) != nil {
		outcome = "DOWNLOAD_FAILED"
		return false
	}
	outcome = "VERIFY_FAILED"
	r.status(ctx, "VERIFYING")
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
	// No CommandContext: after the confirmed stop request the parent exits, but
	// the independent installer must finish committing or rolling back.
	outcome = "INSTALL_FAILED"
	r.send(ctx, "PREPARING", next.SHA256, nil)
	cmd := exec.Command(path, "/S")
	cmd.Dir = root
	hideBrowserConsole(cmd)
	cmd.Env = append(os.Environ(), "DATABUDDY_AUTO_UPDATE=1")
	// A successful commit stops this login process. If setup exits first,
	// the updater is still alive to report failure and remains usable.
	if cmd.Run() == nil {
		outcome = ""
	}
	return false
}

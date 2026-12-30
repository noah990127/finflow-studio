package main

import (
	"context"
	"sync/atomic"
	"time"
)

// Update telemetry never determines install eligibility, refreshes presence or carries error text.
// Old servers may reject this route. Never interpret that as a revoked device grant.
type updateReporter struct {
	api       *API
	installed string
	details   bool
	events    chan updateSnapshot
}

type updateReport struct {
	Phase      string `json:"phase"`
	Version    string `json:"version"`
	Installed  string `json:"installed,omitempty"`
	Target     string `json:"target,omitempty"`
	Progress   *int   `json:"progress,omitempty"`
	Downloaded *int64 `json:"downloadedBytes,omitempty"`
	Total      int64  `json:"totalBytes,omitempty"`
	Rate       *int64 `json:"bytesPerSecond,omitempty"`
}

func (r updateReporter) send(ctx context.Context, phase, target string, progress *int) bool {
	return r.report(ctx, updateReport{Phase: phase, Version: version, Installed: r.installed, Target: target, Progress: progress})
}

func (r updateReporter) report(ctx context.Context, sample updateReport) bool {
	target := sample.Target
	// Do not echo corrupt content from the old installation's baseline file.
	if target != "" && (!installerHash.MatchString(target) || !installerHash.MatchString(r.installed)) {
		return false
	}
	ctx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	var ack struct {
		Accepted bool           `json:"accepted"`
		Details  bool           `json:"details"`
		Update   *updateDisplay `json:"update"`
	}
	ok := r.api.post(ctx, "/update/status", sample, &ack) == nil && ack.Accepted
	if r.events != nil {
		view := ack.Update
		if !ok || view == nil {
			view = &updateDisplay{Phase: sample.Phase, Version: version, Progress: sample.Progress, Downloaded: sample.Downloaded,
				Total: sample.Total, Rate: sample.Rate, ReportedAt: time.Now()}
		}
		r.publish(updateSnapshot{Update: view, Online: true, Unsynced: !ok})
	}
	return ok && ack.Details
}

func (r updateReporter) status(ctx context.Context, phase string) {
	r.send(ctx, phase, "", nil)
}

// Run the HTTP status calls off the download path. Sample actual written bytes
// at most once every two seconds and never publish completion before verification.
func (r updateReporter) download(ctx context.Context, next updateInfo, path string) error {
	var written atomic.Int64
	done, stopped := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(stopped)
		ticker := time.NewTicker(2 * time.Second)
		defer ticker.Stop()
		last, sent := time.Now(), time.Now()
		previous := int64(0)
		r.measure(ctx, 0, next.Size, 0)
		for {
			select {
			case <-done:
				return
			case <-ctx.Done():
				return
			case <-ticker.C:
				// A slow connection can take minutes to gain 5%. Report actual
				// movement, plus a zero-rate heartbeat when the transfer stalls.
				now := time.Now()
				current := min(written.Load(), next.Size)
				if current != previous || now.Sub(sent) >= 6*time.Second {
					rate := min(next.Size, int64(float64(current-previous)/now.Sub(last).Seconds()))
					r.measure(ctx, current, next.Size, rate)
					sent = now
				}
				previous, last = current, now
			}
		}
	}()
	err := r.api.downloadTo(ctx, next, path, &written)
	close(done)
	<-stopped
	return err
}

func (r updateReporter) measure(ctx context.Context, written, total, rate int64) {
	percent := downloadPercent(written, total)
	sample := updateReport{Phase: "DOWNLOADING", Version: version, Installed: r.installed, Progress: &percent}
	if r.details {
		sample.Downloaded, sample.Total, sample.Rate = &written, total, &rate
	}
	r.report(ctx, sample)
}

func downloadPercent(written, total int64) int {
	if total <= 0 {
		return 0
	}
	return min(99, int(written*100/total))
}

type downloadCounter struct{ written *atomic.Int64 }

func (c downloadCounter) Write(data []byte) (int, error) {
	c.written.Add(int64(len(data)))
	return len(data), nil
}

// No release is distinct from a failed request or a verified current version.
func checkPhase(next updateInfo, err error, installed, ignored string) string {
	switch {
	case err != nil:
		return "CHECK_FAILED"
	case next == (updateInfo{}):
		return "UNPUBLISHED"
	case !next.valid():
		return "CHECK_FAILED"
	case next.SHA256 == installed:
		return "CURRENT"
	case next.SHA256 == ignored:
		return "INCOMPATIBLE"
	default:
		return ""
	}
}

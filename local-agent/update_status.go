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
}

type updateReport struct {
	Phase     string `json:"phase"`
	Version   string `json:"version"`
	Installed string `json:"installed,omitempty"`
	Target    string `json:"target,omitempty"`
	Progress  *int   `json:"progress,omitempty"`
}

func (r updateReporter) send(ctx context.Context, phase, target string, progress *int) {
	// Do not echo corrupt content from the old installation's baseline file.
	if target != "" && (!installerHash.MatchString(target) || !installerHash.MatchString(r.installed)) {
		return
	}
	ctx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	var ack struct {
		Accepted bool `json:"accepted"`
	}
	_ = r.api.post(ctx, "/update/status", updateReport{phase, version, r.installed, target, progress}, &ack)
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
		pct := 0
		r.send(ctx, "DOWNLOADING", "", &pct)
		for {
			select {
			case <-done:
				return
			case <-ctx.Done():
				return
			case <-ticker.C:
				current := downloadPercent(written.Load(), next.Size)
				if current-pct >= 5 {
					pct = current
					r.send(ctx, "DOWNLOADING", "", &pct)
				}
			}
		}
	}()
	err := r.api.downloadTo(ctx, next, path, &written)
	close(done)
	<-stopped
	return err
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

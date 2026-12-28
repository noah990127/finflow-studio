package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sync/atomic"
	"time"
)

// Only the signed enterprise distribution sets this in both helper binaries.
// Product version labels themselves may be non-ordered git revisions.
var updateStamp string
var releasePattern = regexp.MustCompile(`^db1-([0-9a-f]{64})-([1-9][0-9]{18})-full$`)
var installerHash = regexp.MustCompile(`^[0-9a-f]{64}$`)

const updateTarget = "windows-amd64"

func newer(current, candidate string) bool {
	old, next := releasePattern.FindStringSubmatch(current), releasePattern.FindStringSubmatch(candidate)
	return old != nil && next != nil && old[1] == next[1] && old[2] < next[2]
}

type updateInfo struct {
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
}

func (u updateInfo) valid() bool {
	return u.Size > 0 && u.Size <= 512<<20 && installerHash.MatchString(u.SHA256)
}

// Only POST to the already paired HTTPS endpoint. No server-supplied URL,
// command, path or arguments. A release switch during download causes a retry.
func (a *API) downloadTo(ctx context.Context, u updateInfo, path string, written *atomic.Int64) error {
	if !u.valid() {
		return errProtocol
	}
	body, _ := json.Marshal(map[string]string{"target": updateTarget, "sha256": u.SHA256})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, a.base+"/update", bytes.NewReader(body))
	if err != nil {
		return errServer
	}
	req.Header.Set("Authorization", a.auth)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept-Encoding", "identity")
	client := *a.client
	client.Timeout = 30 * time.Minute
	resp, err := client.Do(req)
	if err != nil {
		return errRetry
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 || resp.ContentLength != u.Size {
		return errProtocol
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	sum := sha256.New()
	n, err := io.Copy(io.MultiWriter(f, sum, downloadCounter{written}), io.LimitReader(resp.Body, u.Size+1))
	if err == nil {
		err = f.Sync()
	}
	if f.Close() != nil || err != nil || n != u.Size || hex.EncodeToString(sum.Sum(nil)) != u.SHA256 {
		os.Remove(path)
		return errInstallation
	}
	return nil
}

// Owned by the claim loop only. It is the sole party allowed to yield the
// device lock. Downloads and the installer never cancel an in-flight command.
// Explicit retries still fetch the current release and check its signature and version.
func deferDownload(attempt, digest string, manual bool) bool {
	if manual {
		return false
	}
	last, err := readLimited(attempt, 64)
	if err != nil || string(last) != digest {
		return false
	}
	info, err := os.Stat(attempt)
	return err == nil && time.Since(info.ModTime()) < 4*time.Hour
}

type updateQueue struct {
	checks    chan struct{}
	lastCheck string
	offers    <-chan string
	dir       string
}

// A busy updater has no receiver. The server repeats unacknowledged ids on
// subsequent claims. Never queue a second download or block normal jobs.
func (q *updateQueue) request(id string) {
	if q.checks == nil || q.lastCheck == id || !uuid.MatchString(id) {
		return
	}
	select {
	case q.checks <- struct{}{}:
		q.lastCheck = id
	default:
	}
}

func (q *updateQueue) handoff(ctx context.Context, b *browserChild) bool {
	select {
	case q.dir = <-q.offers:
	default:
	}
	if q.dir == "" || ctx.Err() != nil {
		return false
	}
	ready := filepath.Join(q.dir, "ready")
	if !private(ready, false) || !b.drain(ctx) || ctx.Err() != nil {
		return false
	}
	// Timeout and handoff contend for the very same file. If the installer
	// has withdrawn its offer, keep working and reconnect the browser.
	commit := filepath.Join(q.dir, "commit")
	if os.Rename(ready, commit) != nil {
		return false
	}
	// If the installer died after offering the upgrade, keep the worker
	// alive. Timeout and acknowledgement compete for the commit file.
	accepted := filepath.Join(q.dir, "accepted")
	until, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	for until.Err() == nil {
		if private(accepted, false) {
			return true
		}
		wait(until, 50*time.Millisecond, nil)
	}
	return os.Remove(commit) != nil && private(accepted, false)
}

func (b *browserChild) drain(ctx context.Context) bool {
	if b.cmd == nil {
		return true
	}
	// U requests an idle exit, unlike EOF (permission revoked). Never kill.
	_, _ = b.pipe.Write([]byte{'U'})
	select {
	case <-b.done:
		return true
	case <-ctx.Done():
		return false
	case <-time.After(2 * time.Second):
		return false
	}
}

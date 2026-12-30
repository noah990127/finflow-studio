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

type updateQueue struct {
	checks    chan struct{}
	lastCheck string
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

// The UI confirms a specific offer. A periodic check, manual check, old server
// response or update wake hint alone can never authorize download or shutdown.
type releaseDecision struct {
	updateInfo
	Approved bool `json:"approved"`
}

type commitQuery struct {
	Target string `json:"target"`
}

func (a *API) authorizedCommit(ctx context.Context, digest string) bool {
	var reply releaseDecision
	return a.post(ctx, "/update", commitQuery{updateTarget}, &reply) == nil && reply.valid() && reply.Approved && reply.SHA256 == digest
}

func (r *updateReporter) checkOffer(ctx context.Context, ignored string) (updateInfo, bool) {
	r.details = r.send(ctx, "CHECKING", "", nil)
	var reply releaseDecision
	err := r.api.post(ctx, "/update", map[string]string{"target": updateTarget}, &reply)
	if phase := checkPhase(reply.updateInfo, err, r.installed, ignored); phase != "" {
		r.status(ctx, phase)
		return updateInfo{}, false
	}
	if !reply.Approved {
		r.send(ctx, "AVAILABLE", reply.SHA256, nil)
		return updateInfo{}, false
	}
	return reply.updateInfo, true
}

// Long reads, sends and imports can outlast the ordinary claim interval.
// Keep this worker reachable without claiming another job concurrently.
func (q *updateQueue) duringWork(ctx context.Context, a *API) func() {
	if q.checks == nil {
		return func() {}
	}
	ctx, cancel := context.WithCancel(ctx)
	done := make(chan struct{})
	go func() {
		defer close(done)
		for ctx.Err() == nil {
			wait(ctx, 10*time.Second, nil)
			if ctx.Err() != nil {
				return
			}
			q.pollControl(ctx, a)
		}
	}()
	// q.request has exactly one owner: join before the next ordinary claim.
	return func() { cancel(); <-done }
}

func (q *updateQueue) pollControl(ctx context.Context, a *API) {
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	var msg struct {
		UpdateCheck string `json:"updateCheck"`
	}
	if a.post(ctx, "/update/poll", struct{}{}, &msg) == nil {
		q.request(msg.UpdateCheck)
	}
}

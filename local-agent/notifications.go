package main

import (
	"context"
	"encoding/json"
	"math/rand/v2"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"
)

// Never render server-supplied text, open a payload URL, or include an actor,
// organization, document, meeting or job name in a lock-screen notification.
type notification struct{ ID, Lease, Kind string }
type delivery struct {
	ID      string `json:"id"`
	Lease   string `json:"lease"`
	Outcome string `json:"outcome"`
}
type notificationFeed struct {
	api    *API
	store  store
	device string
	seen   []string
	post   func(context.Context, string, bool) bool
}

// Destinations are derived from the approved pairing only. Do not put
// credentials or event identifiers in browser history. Always reauthenticate.
func workbenchURL(base string) string {
	u, err := url.Parse(base)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil ||
		u.RawQuery != "" || u.ForceQuery || strings.Contains(base, "#") ||
		u.EscapedPath() != apiPath || strings.ContainsAny(u.Host, "\\\"%") {
		return ""
	}
	return "https://" + u.Host + "/#/"
}

func (s store) notificationPath() string { return filepath.Join(s.dir, "notifications.dat") }

type noticeHistory struct {
	Device string
	IDs    []string
}

func (f *notificationFeed) restore() {
	path := f.store.notificationPath()
	if !private(f.store.dir, true) || !private(path, false) {
		return
	}
	bytes, err := readLimited(path, 64<<10)
	if err != nil {
		return
	}
	data, err := unprotect(bytes)
	var h noticeHistory
	if err != nil || json.Unmarshal(data, &h) != nil || h.Device != f.device || len(h.IDs) > 512 {
		return
	}
	for _, id := range h.IDs {
		if !uuid.MatchString(id) {
			return
		}
	}
	f.seen = h.IDs
}

func (f *notificationFeed) remember(id string) {
	f.seen = append(f.seen, id)
	if len(f.seen) > 512 {
		f.seen = f.seen[len(f.seen)-512:]
	}
	// Last successful handoffs only. Keep process-local suppression even if the
	// storage volume is unavailable. Never write leases or server payloads.
	if !private(f.store.dir, true) {
		return
	}
	data, err := json.Marshal(noticeHistory{f.device, f.seen})
	if err == nil {
		_ = writePrivate(f.store.notificationPath(), data)
	}
}

func (s store) forgetNotifications() error {
	if err := os.Remove(s.notificationPath()); err != nil && !os.IsNotExist(err) {
		return errState
	}
	return nil
}

func (f *notificationFeed) poll(ctx context.Context) (*delivery, error) {
	var result struct {
		Enabled bool
		Notice  *notification
	}
	if err := f.api.post(ctx, "/notifications/poll", struct{}{}, &result); err != nil {
		return nil, err
	}
	n := result.Notice
	if !result.Enabled || n == nil {
		return nil, nil
	}
	if !uuid.MatchString(n.ID) || !uuid.MatchString(n.Lease) {
		return nil, errProtocol
	}
	switch n.Kind {
	case "TEST", "TEAM", "AI", "DRAFT", "REVIEW":
	default:
		return nil, errProtocol
	}
	receipt := &delivery{n.ID, n.Lease, "FAILED"}
	if slices.Contains(f.seen, n.ID) {
		receipt.Outcome = "SHOWN"
	} else if target := workbenchURL(f.api.base); target != "" && ctx.Err() == nil && f.post(ctx, target, n.Kind == "TEST") {
		f.remember(n.ID)
		receipt.Outcome = "SHOWN"
	}
	return receipt, nil
}

// The notice loop is independent of device work and upgrade checks. A network
// outage, unsupported server or disabled OS notifier cannot stall that work.
func (f *notificationFeed) run(ctx context.Context, reminders <-chan struct{}) {
	f.restore()
	var retry backoff
	for ctx.Err() == nil {
		receipt, err := f.poll(ctx)
		if err != nil {
			delay := retry.next()
			if err == errRevoked || err == errRefused {
				delay = time.Minute
			}
			wait(ctx, delay, nil)
			continue
		}
		retry = backoff{}
		if receipt == nil {
			// A socket hint carries no authority. Cap the peak check rate even
			// if the server sends a burst while HTTPS polling is in flight.
			wait(ctx, 3*time.Second, nil)
			wait(ctx, 22*time.Second+rand.N(10*time.Second), reminders)
			continue
		}
		// On a lost response, retry only this acknowledgement. The next lease
		// has the same event id and is suppressed by the private local ledger.
		until := time.Now().Add(85 * time.Second)
		for ctx.Err() == nil && time.Now().Before(until) {
			var ack struct{ Accepted bool }
			err = f.api.post(ctx, "/notifications/receipt", receipt, &ack)
			if err == nil && ack.Accepted || err != nil && err != errRetry {
				break
			}
			wait(ctx, min(time.Until(until), retry.next()), nil)
		}
		wait(ctx, 8*time.Second+rand.N(4*time.Second), nil)
	}
}

const notificationTitle = "Databuddy 工作台"

func reminder(test bool) string {
	if test {
		return "桌面提醒测试成功。"
	}
	return "有新的事项待查看，请返回工作台核对。"
}

// Hand off independently of the device loop. OS callbacks are short-lived
// and have no access to any device credentials or private task contents.
func postNotification(ctx context.Context, target string, test bool) bool {
	life, stop := context.WithTimeout(ctx, 2*time.Minute)
	ready := make(chan bool, 1)
	go func() {
		defer stop()
		nativeNotification(life, target, reminder(test), ready)
	}()
	timer := time.NewTimer(6 * time.Second)
	defer timer.Stop()
	select {
	case ok := <-ready:
		return ok
	case <-timer.C:
		stop()
		return false
	case <-ctx.Done():
		stop()
		return false
	}
}

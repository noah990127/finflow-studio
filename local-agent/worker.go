package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/rand/v2"
	"slices"
	"time"

	"databuddy/local-agent/internal/welink"
)

type worker struct {
	s     store
	d     *device
	api   *API
	log   io.Writer
	login bool
}

func (w *worker) run(parent context.Context) error {
	ctx, cancel := context.WithCancelCause(parent)
	wake := make(chan struct{}, 1)
	reminders := make(chan struct{}, 1)
	done := make(chan struct{})
	go func() {
		defer close(done)
		if err := w.api.listen(ctx, wake, reminders, w.log); err != nil {
			cancel(err)
		}
	}()
	var notificationsDone chan struct{}
	defer func() {
		cancel(nil)
		<-done
		if notificationsDone != nil {
			<-notificationsDone
		}
	}()
	if w.d.Pending != nil {
		if err := w.report(ctx, w.d.Pending, "SEND"); err != nil {
			return err
		}
	}
	c, err := w.d.connector()
	if err != nil {
		return err
	}
	if c.ConfigDigest() != w.d.ConfigDigest {
		return errChanged
	}
	claims := *w.api
	claims.minutes = w.d.Unified && c.CanReadMinutes(w.d.Actor)
	var updates updateQueue
	updaterStarted := false
	var browser browserChild
	defer browser.stop()
	var retry backoff
	var series seriesScan
	last := ""
	for ctx.Err() == nil {
		var next claim
		if err := claims.post(ctx, "/claim", w.presence(), &next); err != nil {
			if err != errRetry {
				return err
			}
			if retry.delay == 0 {
				fmt.Fprintln(w.log, errRetry, "，稍后重试")
			}
			wait(ctx, retry.next(), nil)
			continue
		}
		retry = backoff{}
		if next.State != "ACTIVE" && (next.State != "PENDING" || next.Job != nil) {
			return errProtocol
		}
		// Only a worker which has authenticated and received its first active claim
		// may acknowledge a newly installed release.
		if next.State == "ACTIVE" && !updaterStarted {
			updates = startUpdater(ctx, w)
			updaterStarted = true
			claims.updateChecks = updates.checks != nil
			if claims.updateChecks {
				select {
				case wake <- struct{}{}:
				default:
				}
			}
		}
		if next.State == "ACTIVE" {
			updates.request(next.UpdateCheck)
		}
		if w.d.Unified && next.State == "ACTIVE" {
			if next.Grants == nil {
				if next.Job == nil || next.Job.Kind != "MINUTES" {
					return errProtocol
				}
				// An extension without explicit grants always fails closed.
				next.Grants = &permissions{}
			}
			if !next.Grants.Meetings {
				series = seriesScan{}
			}
			browser.sync(w, next.Grants.Browser)
			if notificationsDone == nil && w.d.Approved {
				notificationsDone = make(chan struct{})
				feed := notificationFeed{api: w.api, store: w.s, device: w.d.ID, post: postNotification}
				go func() {
					defer close(notificationsDone)
					feed.run(ctx, reminders)
				}()
			}
		}
		if next.State != last {
			last = next.State
			if last == "ACTIVE" {
				fmt.Fprintln(w.log, "设备已授权，按网页请求执行")
			} else {
				fmt.Fprintln(w.log, "请在网页确认设备指纹后授权")
			}
		}
		if next.Job == nil {
			if next.State == "ACTIVE" && (!w.d.Unified || next.Grants.Meetings) && c.MeetingSource() == "CLI" {
				finish := updates.duringWork(ctx, w.api)
				more, err := series.step(ctx, w, c)
				finish()
				if err != nil {
					return err
				}
				if more {
					continue
				}
			}
			wait(ctx, 13*time.Second+rand.N(4*time.Second), wake)
			continue
		}
		finish := updates.duringWork(ctx, w.api)
		err = w.process(ctx, c, next.Job, next.Grants)
		finish()
		if err != nil {
			return err
		}
	}
	return context.Cause(ctx)
}

func (w *worker) presence() map[string]string {
	if w.login {
		return map[string]string{"mode": "LOGIN"}
	}
	return map[string]string{}
}

type connector interface {
	Capabilities() []string
	CanReadMinutes(actor string) bool
	Execute(context.Context, string, string, json.RawMessage) (json.RawMessage, error)
}

func (w *worker) configMatches() bool {
	current, err := w.d.connector()
	return err == nil && current.ConfigDigest() == w.d.ConfigDigest
}

func (w *worker) process(ctx context.Context, c connector, j *job, grants *permissions) error {
	if !uuid.MatchString(j.ID) || !uuid.MatchString(j.Lease) || (j.Kind != "MINUTES" && !slices.Contains(c.Capabilities(), j.Kind)) {
		return errProtocol
	}
	// MINUTES is an optional extension. It reports a denied read without
	// interrupting unrelated desktop work; legacy jobs keep their old rules.
	if w.d.Unified && j.Kind != "MINUTES" {
		if grants == nil || (j.Kind == "SEND" && !grants.Send) || (j.Kind != "SEND" && !grants.Meetings) {
			return errProtocol
		}
	}
	// Use the original connector, and stop if the local grant was changed.
	if !w.configMatches() {
		return errChanged
	}
	if err := context.Cause(ctx); err != nil {
		return err
	}
	r := &receipt{ID: j.ID, Lease: j.Lease, Outcome: "FAILED", Result: json.RawMessage("{}")}
	if j.Kind == "MINUTES" && (!w.d.Unified || grants == nil || !grants.Meetings || !c.CanReadMinutes(w.d.Actor)) {
		return w.report(ctx, r, j.Kind)
	}
	if j.Kind == "SEND" {
		// Write the conservative outcome BEFORE crossing the side-effect boundary.
		// If the process dies, restart reports this lease; it never executes it.
		if j.ID == w.d.LastSend {
			return errProtocol
		}
		r.Outcome = "UNCERTAIN"
		w.d.LastSend = j.ID
		w.d.Pending = r
		if err := w.s.save(w.d); err != nil {
			return err
		}
	}
	result, err := c.Execute(ctx, j.ID, j.Kind, j.Input)
	if err == nil {
		r.Outcome = "SUCCESS"
		r.Result = result
	} else {
		var local *welink.Error
		if errors.As(err, &local) {
			if !local.Ambiguous && (j.Kind != "SEND" || ctx.Err() == nil) {
				r.Outcome = "FAILED"
			}
			fmt.Fprintln(w.log, local.Message)
		}
	}
	if w.login && j.Kind != "SEND" && errors.Is(context.Cause(ctx), context.Canceled) {
		// This read was interrupted before submitting any receipt. Release its
		// lease promptly. Do not transmit partial content or start new work.
		cleanup, stop := context.WithTimeout(context.Background(), 1500*time.Millisecond)
		defer stop()
		_ = w.report(cleanup, &receipt{ID: j.ID, Lease: j.Lease, Outcome: "FAILED", Result: json.RawMessage("{}")}, j.Kind)
		return context.Cause(ctx)
	}
	if j.Kind == "SEND" {
		if err := w.s.save(w.d); err != nil {
			return err
		}
	}
	return w.report(ctx, r, j.Kind)
}

// A lost reply may mean the service already accepted the result. Retry only
// the same receipt, blocking further claims until it settles or access ends.
func (w *worker) report(ctx context.Context, r *receipt, kind string) error {
	api := *w.api
	if kind == "IMPORT" && r.Outcome == "SUCCESS" {
		// Opt-in summarization may run synchronously on this endpoint.
		client := *api.client
		client.Timeout = 350 * time.Second
		api.client = &client
	}
	var retry backoff
	for ctx.Err() == nil {
		var reply struct{ Accepted bool }
		err := api.post(ctx, "/receipt", r, &reply)
		switch err {
		case errRetry:
			if retry.delay == 0 {
				fmt.Fprintln(w.log, "回执传输失败，将重试回执")
			}
			wait(ctx, retry.next(), nil)
			continue
		case errReceipt:
			fmt.Fprintln(w.log, err)
		case nil:
			if !reply.Accepted {
				return errProtocol
			}
		default:
			return err
		}
		if w.d.Pending != nil {
			w.d.Pending = nil
			return w.s.save(w.d)
		}
		return nil
	}
	return context.Cause(ctx)
}

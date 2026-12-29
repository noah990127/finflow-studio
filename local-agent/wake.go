package main

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/coder/websocket"
)

// Wakes are coalesced, carry no authority, and never contain executable work.
// HTTPS polling runs independently even if WebSocket is unavailable.
func (a *API) listen(ctx context.Context, wake, reminders chan<- struct{}, log io.Writer) error {
	var retry backoff
	for ctx.Err() == nil {
		wsURL := "ws" + strings.TrimPrefix(a.base, "http") + "/wake"
		ws, resp, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{
			HTTPClient: a.client, HTTPHeader: http.Header{"Authorization": {a.auth}},
		})
		if err != nil {
			if resp != nil && (resp.StatusCode == 401 || resp.StatusCode == 403) {
				return errRevoked
			}
		} else {
			since := time.Now()
			fmt.Fprintln(log, "WebSocket 已连接")
			readHints(ctx, ws, wake, reminders, log)
			if time.Since(since) > time.Minute {
				retry = backoff{}
			}
		}
		if ctx.Err() != nil {
			break
		}
		if retry.delay == 0 || err == nil {
			fmt.Fprintln(log, "WebSocket 已断开，继续轮询")
		}
		wait(ctx, retry.next(), nil)
	}
	return nil
}

func readHints(ctx context.Context, ws *websocket.Conn, wake, reminders chan<- struct{}, log io.Writer) {
	ctx, cancel := context.WithCancel(ctx)
	defer ws.CloseNow()
	defer cancel()
	ws.SetReadLimit(1024)
	go func() {
		ticker := time.NewTicker(30 * time.Second)
		defer ticker.Stop()
		defer cancel()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				ping, stop := context.WithTimeout(ctx, 10*time.Second)
				err := ws.Ping(ping)
				stop()
				if err != nil {
					return
				}
			}
		}
	}()
	for {
		kind, data, err := ws.Read(ctx)
		if err != nil {
			return
		}
		if kind == websocket.MessageText && string(data) == "wake" {
			select {
			case reminders <- struct{}{}:
			default:
			}
			select {
			case wake <- struct{}{}:
				fmt.Fprintln(log, "WebSocket 收到唤醒")
			default:
			}
		}
	}
}

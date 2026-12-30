package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base32"
	"encoding/hex"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"regexp"
	"strings"
	"sync/atomic"
	"time"

	"databuddy/local-agent/internal/welink"
)

// The loopback protocol is deliberately smaller than the device protocol.
// No URLs, credentials, pairing codes, job arguments or commands cross it.
const discoveryHost = "127.0.0.1:47831"

var probePattern = regexp.MustCompile("^[0-9a-f]{64}$")

func proof(s string) string {
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}

type desktopOffer struct {
	code      string
	claimed   chan struct{}
	used      atomic.Bool
	declined  atomic.Bool
	noticed   chan struct{}
	confirmed atomic.Pointer[string]
}

func newOffer() *desktopOffer {
	var raw [13]byte
	rand.Read(raw[:])
	return &desktopOffer{code: base32.StdEncoding.EncodeToString(raw[:])[:20], claimed: make(chan struct{}), noticed: make(chan struct{}, 1)}
}

// Copy only immutable fields. The running worker may be recording a receipt.
func discovery(origin, id, fingerprint, actor string, offer *desktopOffer, account func(context.Context) string) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host, _, err := net.SplitHostPort(r.RemoteAddr)
		if err != nil || host != "127.0.0.1" || r.Host != discoveryHost || len(r.Header.Values("Origin")) != 1 ||
			r.Header.Get("Origin") != origin || !strings.HasPrefix(origin, "https://") ||
			r.Header.Get("Authorization") != "" || r.Header.Get("Cookie") != "" ||
			(r.RequestURI != "/v1/discover" && r.RequestURI != "/v1/connect" && r.RequestURI != "/v1/account") {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Access-Control-Allow-Origin", origin)
		w.Header().Set("Vary", "Origin")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		if r.Method == http.MethodOptions && r.Header.Get("Access-Control-Request-Method") == "POST" {
			w.Header().Set("Access-Control-Allow-Methods", "POST")
			w.Header().Set("Access-Control-Allow-Headers", "Content-Type")
			w.Header().Set("Access-Control-Allow-Private-Network", "true")
			w.WriteHeader(http.StatusNoContent)
			return
		}
		if r.Method != http.MethodPost || r.Header.Get("Content-Type") != "application/json" || r.ContentLength != 66 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		body, err := io.ReadAll(io.LimitReader(r.Body, 67))
		var nonce string
		if err != nil || len(body) != 66 || json.Unmarshal(body, &nonce) != nil || !probePattern.MatchString(nonce) {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		if r.RequestURI == "/v1/account" {
			if offer != nil || id == "" || account == nil || nonce != proof("welink:"+id+":"+fingerprint) {
				w.WriteHeader(http.StatusForbidden)
				return
			}
			json.NewEncoder(w).Encode(map[string]string{"state": account(r.Context())})
			return
		}
		if r.RequestURI == "/v1/connect" {
			if offer == nil || offer.declined.Load() || nonce != proof(offer.code) || !offer.used.CompareAndSwap(false, true) {
				w.WriteHeader(http.StatusConflict)
				return
			}
			w.WriteHeader(http.StatusNoContent)
			close(offer.claimed)
			return
		}
		if offer == nil {
			// The page matches this fresh proof against the signed-in user's
			// summaries. Do not expose a stable machine ID to a different login.
			result := map[string]string{"state": "paired", "proof": proof(nonce + ":" + id + ":" + fingerprint)}
			if account != nil {
				result["accounts"] = "v1"
			}
			json.NewEncoder(w).Encode(result)

			return
		}
		challenge := proof(offer.code)
		if offer.declined.Load() {
			// Let only the initiating tab recognize its cancelled attempt. Never
			// advertise the pending device as paired before local consent.
			if json.NewEncoder(w).Encode(map[string]string{"state": "declined", "proof": proof(challenge + ":device:" + fingerprint)}) == nil {
				select {
				case offer.noticed <- struct{}{}:
				default:
				}
			}
			return
		}
		if confirmed := offer.confirmed.Load(); confirmed != nil {
			json.NewEncoder(w).Encode(map[string]string{"state": "paired", "proof": proof(nonce + ":" + *confirmed + ":" + fingerprint)})
			return
		}
		json.NewEncoder(w).Encode(map[string]string{"state": "ready", "challenge": challenge,
			"accountCheck": proof(challenge + ":user:" + actor), "proof": proof(challenge + ":device:" + fingerprint)})
	})
}

func discoverable(d *device) bool {
	return d.Enterprise && d.Unified && d.Server == studioOrigin && enterpriseDigest != "" &&
		releasePattern.MatchString(updateStamp) && welink.CheckDesktop() == nil
}

// Only signed enterprise installations on the employee's interactive desktop.
// A port conflict must never prevent the worker or manual pairing from working.
func announcePaired(d *device) func() {
	if !discoverable(d) {
		return func() {}
	}
	// A browser reconnecting while an old window is closing can briefly
	// occupy the port. Recover without delaying work or restarting the worker.
	snapshot := *d
	return keepDiscovery(func() (func(), bool) { return announce(&snapshot, nil) }, 2*time.Second)
}

func keepDiscovery(listen func() (func(), bool), delay time.Duration) func() {
	if stop, ok := listen(); ok {
		return stop
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			wait(ctx, delay, nil)
			if ctx.Err() != nil {
				return
			}
			if stop, ok := listen(); ok {
				<-ctx.Done()
				stop()
				return
			}
			delay = min(delay*2, 30*time.Second)
		}
	}()
	return func() {
		cancel()
		<-done
	}
}

func announce(d *device, offer *desktopOffer) (func(), bool) {
	if !discoverable(d) {
		return func() {}, false
	}
	listener, err := net.Listen("tcp4", discoveryHost)
	if err != nil {
		return func() {}, false
	}
	// The browser normalizes domain case and the default port in Origin.
	origin := strings.TrimSuffix(strings.ToLower(d.Server), ":443")
	srv := &http.Server{Handler: discovery(origin, d.ID, d.fingerprint(), d.Actor, offer, accountProbe(d)),
		ReadTimeout: 3 * time.Second, WriteTimeout: 17 * time.Second, IdleTimeout: 5 * time.Second,
		MaxHeaderBytes: 8 << 10}
	go srv.Serve(listener)
	return func() {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		if srv.Shutdown(ctx) != nil {
			srv.Close()
		}
	}, true
}

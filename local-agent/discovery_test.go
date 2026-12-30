package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"strings"
	"testing"
	"time"
)

func TestDiscoveryBoundaryAndSingleUse(t *testing.T) {
	const origin = "https://studio.example"
	offer := newOffer()
	if !codePattern.MatchString(offer.code) {
		t.Fatal("bad code")
	}
	handler := discovery(origin, "", "07FB46EB94AC", "alice", offer, nil)
	request := func(path, payload string, edit func(*http.Request)) *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", path, strings.NewReader(payload))
		req.Host = discoveryHost
		req.RemoteAddr = "127.0.0.1:49152"
		req.Header.Set("Origin", origin)
		req.Header.Set("Content-Type", "application/json")
		if edit != nil {
			edit(req)
		}
		r := httptest.NewRecorder()
		handler.ServeHTTP(r, req)
		return r
	}
	nonce := proof("local")
	payload := "\"" + nonce + "\""
	for _, change := range []func(*http.Request){
		func(r *http.Request) { r.Host = "remote.example" },
		func(r *http.Request) { r.RemoteAddr = "10.0.0.1:2345" },
		func(r *http.Request) { r.Header.Set("Origin", origin+".evil") },
		func(r *http.Request) { r.Header.Del("Origin") },
		func(r *http.Request) { r.Header.Add("Origin", origin) },
		func(r *http.Request) { r.Header.Set("Cookie", "session=web") },
		func(r *http.Request) { r.Header.Set("Content-Type", "text/plain") },
		func(r *http.Request) { r.Method = "GET" },
	} {
		if request("/v1/discover", payload, change).Code < 400 {
			t.Fatal("accepted unsafe probe")
		}
	}
	preflight := request("/v1/discover", "", func(r *http.Request) {
		r.Method = "OPTIONS"
		r.Header.Set("Access-Control-Request-Method", "POST")
	})
	if preflight.Code != 204 || preflight.Header().Get("Access-Control-Allow-Origin") != origin || preflight.Header().Get("Access-Control-Allow-Private-Network") != "true" {
		t.Fatal("preflight")
	}
	for _, url := range []string{"/v1/discover?token=x", "/v1/run", "/"} {
		if request(url, payload, nil).Code != 403 {
			t.Fatal("unrecognized route")
		}
	}
	info := request("/v1/discover", payload, nil)
	var result map[string]string
	if info.Code != 200 || json.Unmarshal(info.Body.Bytes(), &result) != nil || result["challenge"] != proof(offer.code) ||
		strings.Contains(info.Body.String(), offer.code) || strings.Contains(info.Body.String(), "alice") {
		t.Fatal("discovery leaked credentials or invalid challenge")
	}
	if request("/v1/connect", payload, nil).Code != 409 {
		t.Fatal("accepted stale nonce")
	}
	body := "\"" + result["challenge"] + "\""
	if request("/v1/connect", body, nil).Code != 204 || request("/v1/connect", body, nil).Code != 409 {
		t.Fatal("offer replayed")
	}
	select {
	case <-offer.claimed:
	default:
		t.Fatal("no claim")
	}
	handler = discovery(origin, deviceID, "07FB46EB94AC", "alice", nil, func(context.Context) string { return "LOGIN_REQUIRED" })
	info = request("/v1/discover", payload, nil)
	if strings.Contains(info.Body.String(), deviceID) || !strings.Contains(info.Body.String(), proof(nonce+":"+deviceID+":07FB46EB94AC")) || request("/v1/connect", body, nil).Code != 409 {
		t.Fatal("paired disclosure or enrollment")
	}
	if request("/v1/account", payload, nil).Code != 403 {
		t.Fatal("wrong device")
	}
	state := request("/v1/account", "\""+proof("welink:"+deviceID+":07FB46EB94AC")+"\"", nil)
	if state.Code != 200 || strings.TrimSpace(state.Body.String()) != `{"state":"LOGIN_REQUIRED"}` {
		t.Fatal("unexpected status")
	}
}

// Optional integration test with scripts/verify-desktop-welcome.py. A disposable
// TLS server and the real browser drive enrollment. No CLI, desktop grants on
// disk, OS startup registration, or access to an employee's workstation.
func TestBrowserEnrollmentProtocol(t *testing.T) {
	origin := os.Getenv("STUDIO_TEST_ENROLL_ORIGIN")
	if origin == "" {
		t.Skip("requires disposable loopback Studio")
	}
	if !regexp.MustCompile(`^https://127\.0\.0\.1:[0-9]{1,5}$`).MatchString(origin) {
		t.Fatal("loopback only")
	}
	ca, err := os.ReadFile(os.Getenv("STUDIO_TEST_ENROLL_CA"))
	if err != nil {
		t.Fatal(err)
	}
	var raw [32]byte
	rand.Read(raw[:])
	pairOnly := os.Getenv("STUDIO_TEST_ENROLL_PAIR_ONLY") == "1"
	actor := "organizer"
	if pairOnly {
		actor = "newcomer"
	}
	d := device{Server: origin, CA: ca, Actor: actor, Secret: base64.RawURLEncoding.EncodeToString(raw[:])}
	start := func(offer *desktopOffer) *http.Server {
		ln, err := net.Listen("tcp4", discoveryHost)
		if err != nil {
			t.Fatal(err)
		}
		// Exercise protocol states only. No employee CLI or workstation access.
		status := func(context.Context) string {
			if _, err := os.Stat(os.Getenv("STUDIO_TEST_ENROLL_CA") + ".authorized"); err == nil {
				return "READY"
			}
			return "LOGIN_REQUIRED"
		}
		srv := &http.Server{Handler: discovery(origin, d.ID, d.fingerprint(), d.Actor, offer, status), ReadTimeout: 4 * time.Second}
		go srv.Serve(ln)
		t.Cleanup(func() { srv.Close() })
		return srv
	}
	// The disposable peer must survive several fresh browser contexts, including
	// a denied permission check. The harness still requires exit within 12s
	// of revocation. No device API or production timeout changes here.
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Minute)
	defer cancel()
	offer := newOffer()
	srv := start(offer)
	t.Log("ready for web")
	select {
	case <-offer.claimed:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	srv.Shutdown(ctx)
	api, err := newAPI(&d, false)
	if err != nil {
		t.Fatal(err)
	}
	var paired struct{ DeviceID, Fingerprint, Actor string }
	if err = api.post(ctx, "/pair", map[string]any{"code": offer.code, "name": "验收电脑", "secret": d.Secret, "capabilities": []string{"LIST", "IMPORT"}, "meetingSource": "CLI", "unified": true}, &paired); err != nil {
		t.Fatal(err)
	}
	if paired.Actor != d.Actor || paired.Fingerprint != d.fingerprint() {
		t.Fatal("mismatch")
	}
	d.ID = paired.DeviceID
	start(nil)
	api, err = newAPI(&d, false)
	if err != nil {
		t.Fatal(err)
	}
	if err = api.awaitGrant(ctx); err != nil {
		t.Fatal(err)
	}
	var claim claim
	wantMeetings := !pairOnly
	if err = api.post(ctx, "/claim", map[string]string{"mode": "LOGIN"}, &claim); err != nil || claim.Job != nil || claim.Grants == nil || claim.Grants.Meetings != wantMeetings || claim.Grants.Browser || claim.Grants.Send {
		t.Fatal("unexpected grants", err)
	}
	t.Log("online")
	for ctx.Err() == nil {
		var status struct{ State string }
		if err = api.post(ctx, "/status", struct{}{}, &status); err == errRevoked {
			return
		}
		wait(ctx, time.Second, nil)
	}
	t.Fatal("not revoked")
}

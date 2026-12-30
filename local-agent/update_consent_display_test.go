package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestUpdateTrayRemindsOnlyForValidAvailableOffers(t *testing.T) {
	a, b := strings.Repeat("a", 64), strings.Repeat("b", 64)
	available := func(offer string) updateSnapshot {
		return updateSnapshot{Online: true, Update: &updateDisplay{Phase: "AVAILABLE", Offer: offer}}
	}
	var tray trayOffers
	count := 0
	show := func(text string) bool {
		if !strings.Contains(text, "确认") || strings.Contains(text, a) || strings.Contains(text, b) {
			t.Fatal("unexpected package data or missing confirmation notice")
		}
		count++
		return true
	}
	notReady := available(a)
	for _, invalid := range []updateSnapshot{
		{}, {Online: true}, {Update: notReady.Update}, {Update: notReady.Update, Online: true, Unsynced: true},
		{Update: notReady.Update, Online: true, Control: "PENDING"}, {Online: true, Update: &updateDisplay{Phase: "CURRENT", Offer: a}},
		available(""), available(a + "\n"), available(strings.ToUpper(a)),
	} {
		if invalid.installOffer() != "" {
			t.Fatal("invalid status eligible for install")
		}
		tray.remind(invalid, show)
	}
	if count != 0 {
		t.Fatal("notified about an invalid offer")
	}
	for _, digest := range []string{a, a, b, b, a} {
		sample := available(digest)
		if sample.installOffer() != digest || strings.Contains(sample.text(time.Now()), digest) {
			t.Fatal("incorrect offer binding or unsafe display")
		}
		tray.remind(sample, show)
	}
	if count != 2 {
		t.Fatal("expected one notification per release")
	}
	now := time.Now()
	tray.pending, tray.until = a, now.Add(90*time.Second)
	if tray.current(available(a), now).installOffer() != "" || tray.current(available(a), tray.until).installOffer() != a {
		t.Fatal("duplicate confirmation allowed, or request expiry lost")
	}
	tray.pending, tray.until = a, now.Add(90*time.Second)
	tray.current(updateSnapshot{Online: true, Update: &updateDisplay{Phase: "DOWNLOAD_FAILED"}}, now)
	if tray.current(available(a), now).installOffer() != a {
		t.Fatal("fresh check after failure cannot be confirmed")
	}
}

func TestUpdateInstallOnlyAfterExplicitDigestConfirmation(t *testing.T) {
	w := fixture(t)
	offer := strings.Repeat("d", 64)
	var confirmations atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		var body map[string]any
		if r.Method != "POST" || r.Header.Get("Authorization") != w.d.authorization() || json.NewDecoder(r.Body).Decode(&body) != nil {
			t.Error("unexpected update origin, method or body")
		}
		switch r.URL.RequestURI() {
		case apiPath + "/update/status":
			if len(body) != 1 || body["read"] != true {
				t.Error("read must not include consent")
			}
			fmt.Fprintf(rw, `{"online":true,"control":"READY","update":{"phase":"AVAILABLE","offer":%q}}`, offer)
		case apiPath + "/update/install":
			if len(body) != 2 || body["confirmed"] != true || body["offer"] != offer {
				t.Error("confirmation not tied to displayed offer")
			}
			switch confirmations.Add(1) {
			case 1:
				rw.WriteHeader(http.StatusNotFound)
			case 2:
				fmt.Fprint(rw, `{"accepted":false}`)
			case 3:
				fmt.Fprint(rw, `{"accepted":true}`)
			default:
				t.Error("unexpected retry")
			}
		default:
			t.Error("confirmation must not download or issue a check")
		}
	}))
	defer server.Close()
	w.api.base, w.api.client.Transport = server.URL+apiPath, server.Client().Transport
	current, err := w.api.readUpdate(t.Context())
	if err != nil || current.installOffer() != offer || confirmations.Load() != 0 {
		t.Fatal("reading update state should never confirm", err)
	}
	if w.api.confirmInstall(t.Context(), offer+"!") == nil || confirmations.Load() != 0 {
		t.Fatal("malformed release submitted")
	}
	for attempt := 1; attempt <= 3; attempt++ {
		err = w.api.confirmInstall(t.Context(), current.installOffer())
		if (attempt == 3) != (err == nil) || confirmations.Load() != int32(attempt) {
			t.Fatal("wrong acknowledgement or automatic retry", err)
		}
	}
}

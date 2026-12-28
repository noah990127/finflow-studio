package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"testing"
)

func TestMinutesClaimRequiresUnifiedActorAndLiveMeetingGrant(t *testing.T) {
	for _, tc := range []struct {
		name, actor, probe                      string
		unified, configured, advertise, success bool
	}{
		{"granted", "local:alice", "probe-minutes", true, true, true, true},
		{"older-adapter", "local:alice", "probe-v1", true, true, true, false},
		{"unconfigured", "local:alice", "probe-minutes", true, false, false, false},
		{"wrong-actor", "local:bob", "probe-minutes", true, true, false, false},
		{"legacy-device", "local:alice", "probe-minutes", false, true, false, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			w := fixture(t)
			commands := map[string][]string{"IDENTITY": {tc.probe}, "LIST": {tc.probe}, "IMPORT": {tc.probe}}
			if tc.configured {
				commands["MINUTES"] = []string{"probe-minutes"}
			}
			writeCLI(t, w.d.ConfigPath, "local:alice", commands, map[string]any{"protocol": "welink-cli/v1"})
			w.d.Unified, w.d.Actor = tc.unified, tc.actor
			c, err := w.d.connector()
			if err != nil {
				t.Fatal(err)
			}
			w.d.ConfigDigest = c.ConfigDigest()
			var claimed, received int
			w.api.client.Transport = roundTrip(func(r *http.Request) (*http.Response, error) {
				if (r.Header.Get("X-Databuddy-Minutes") == "1") != (tc.advertise && r.URL.Path == apiPath+"/claim") {
					t.Error("unexpected capability negotiation")
				}
				switch r.URL.Path {
				case apiPath + "/wake":
					return reply(503, "")
				case apiPath + "/claim":
					if raw, _ := io.ReadAll(r.Body); string(raw) != "{}" {
						t.Error("changed claim payload")
					}
					claimed++
					grant := `"grants":{"meetings":true},`
					switch claimed {
					case 1:
						grant = ""
					case 2:
						grant = `"grants":{"meetings":false,"send":true},`
					case 3:
					default:
						return reply(403, "")
					}
					return reply(200, fmt.Sprintf(`{"state":"ACTIVE",%s"job":{"id":"%s","lease":"%s","kind":"MINUTES","input":{"keyword":"研发计划"}}}`, grant, jobID, lease))
				case apiPath + "/receipt":
					received++
					var rec receipt
					if json.NewDecoder(r.Body).Decode(&rec) != nil || rec.ID != jobID || rec.Lease != lease {
						t.Fatal("invalid receipt")
					}
					want, result := "FAILED", "{}"
					if received == 3 && tc.success {
						want, result = "SUCCESS", `{"text":"已发布纪要"}`
					}
					if rec.Outcome != want || string(rec.Result) != result || w.d.Pending != nil {
						t.Errorf("claim %d leaked data or failed to return an authorized excerpt", received)
					}
					return reply(200, `{"accepted":true}`)
				}
				t.Error("unexpected endpoint")
				return reply(403, "")
			})
			if err := w.run(t.Context()); err != errRevoked || claimed != 4 || received != 3 {
				t.Fatal("unsupported or unauthorized request interrupted polling", err, claimed, received)
			}
		})
	}
}

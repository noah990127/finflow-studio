package welink

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestReadyMeetingsFilterPrivateRowsAndKeepManualFormat(t *testing.T) {
	list := []byte(`{"account":"alice","meetings":[
	{"id":"legacy","title":"周会","heldAt":"2026-03-15T09:00:00+08:00","seriesId":"weekly"},
	{"id":"pending","title":"周会","heldAt":"2026-03-15T09:00:00+08:00","seriesId":"weekly","endedAt":"2026-03-15T10:00:00+08:00","transcriptReady":false},
	{"id":"unknownEnd","title":"周会","heldAt":"2026-03-15T09:00:00+08:00","seriesId":"weekly","transcriptReady":true},
	{"id":"wrongDate","title":"周会","heldAt":"2026-03-15T09:00:00+08:00","seriesId":"weekly","endedAt":"bad","transcriptReady":true},
	{"id":"backwards","title":"周会","heldAt":"2026-03-15T09:00:00+08:00","seriesId":"weekly","endedAt":"2026-03-15T08:59:59+08:00","transcriptReady":true},
	{"id":"future","title":"周会","heldAt":"2026-03-15T12:00:00+08:00","seriesId":"weekly","endedAt":"2026-03-15T14:00:01+08:00","transcriptReady":true},
	{"id":"old","title":"周会","heldAt":"2026-03-15T08:29:59+08:00","seriesId":"weekly","endedAt":"2026-03-15T10:00:00+08:00","transcriptReady":true},
	{"id":"once","title":"周会","heldAt":"2026-03-15T09:00:00+08:00","endedAt":"2026-03-15T10:00:00+08:00","transcriptReady":true},
	{"id":"unbound","title":"周会","heldAt":"2026-03-15T09:00:00+08:00","seriesId":"other","endedAt":"2026-03-15T10:00:00+08:00","transcriptReady":true},
	{"id":"match","title":"可改名","heldAt":"2026-03-15T08:30:00+08:00","seriesId":"weekly","endedAt":"2026-03-15T10:00:00+08:00","transcriptReady":true}]}`)
	r := request{ExpectedAccount: "alice", Op: "LIST", Date: "2026-03-15"}
	items, err := parseList(r, list)
	if err != nil {
		t.Fatal(err)
	}
	key := sha256.Sum256([]byte("SERIES\nweekly"))
	since := time.Date(2026, 3, 15, 0, 30, 0, 0, time.UTC)
	rule := SeriesRule{testID, 2, hex.EncodeToString(key[:]), since}
	got := eligibleMeetings(items, map[string]SeriesRule{rule.SeriesHash: rule}, time.Date(2026, 3, 15, 6, 0, 0, 0, time.UTC))
	if len(got) != 1 || got[0].MeetingID != "match" || got[0].BindingID != testID || got[0].SeriesID != "weekly" || got[0].Version != 2 {
		t.Fatal("only a final occurrence from the authorized series since opt-in can be sent")
	}
	manual, err := result(r, list)
	var output listing
	if err != nil || !decode(manual, &output) || len(output.Meetings) != 10 || strings.Contains(string(manual), "transcriptReady") || strings.Contains(string(manual), "endedAt") {
		t.Fatal("manual listing must retain existing wire format", err)
	}
}

func TestAutomaticImportEnvelopeAndNoGrantLeakage(t *testing.T) {
	c := new(Connector)
	r, err := c.request(testID, "IMPORT", []byte(`{"meetingId":"m1","automatic":"1"}`))
	if err != nil || !r.RequestAttestation {
		t.Fatal("automatic import was not recognized")
	}
	r.ExpectedAccount = "alice"
	wire, _ := json.Marshal(r)
	if strings.Contains(string(wire), "automatic") || !strings.Contains(string(wire), `"requestAttestation":true`) {
		t.Fatal("internal policy sent to CLI")
	}
	for _, bad := range []string{`{"meetingId":"m1","automatic":"0"}`, `{"meetingId":"m1","automatic":true}`, `{"meetingId":"m1","automatic":"1","seriesId":"unsolicited"}`} {
		if _, err := c.request(testID, "IMPORT", []byte(bad)); err != badInput {
			t.Fatal("bad grant accepted")
		}
	}
	dir := load(t, config{ExportDir: t.TempDir()})
	execute(t, dir, "IMPORT", `{"meetingId":"m1","automatic":"1"}`, badInput)
	if _, err := dir.ReadyMeetings(t.Context(), "2026-03-15", []SeriesRule{{}}); err != denied {
		t.Fatal("exports may not be scanned")
	}

	signature := base64.RawURLEncoding.EncodeToString(make([]byte, 64))
	proof := "e30." + signature
	input := func(proof string) []byte {
		raw, _ := json.Marshal(map[string]string{"text": "文本", "account": "alice", "attestation": proof})
		return raw
	}
	got, err := result(r, input(proof))
	if err != nil || string(got) != `{"text":"文本","attestation":"`+proof+`"}` {
		t.Fatal("automatic receipt did not preserve proof")
	}
	for _, bad := range []string{"", "c2VjcmV0", "e30.", "e30.abc", "e30=." + signature, "e30." + signature + "=", "e30\n." + signature, "e30." + signature + ".attack", strings.Repeat("a", 65536) + "." + signature} {
		raw, err := result(r, input(bad))
		if err != nil || string(raw) != `{"text":"文本"}` {
			t.Fatal("malformed evidence must downgrade to draft only")
		}
	}
	r.RequestAttestation = false
	wire, _ = json.Marshal(r)
	if strings.Contains(string(wire), "requestAttestation") {
		t.Fatal("manual import requested identities")
	}
	raw, err := result(r, input(proof))
	if err != nil || string(raw) != `{"text":"文本"}` {
		t.Fatal("manual import must never include speaker evidence")
	}
}

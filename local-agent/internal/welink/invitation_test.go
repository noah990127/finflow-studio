package welink

import (
	"crypto/sha256"
	"encoding/hex"
	"strings"
	"testing"
)

func TestInvitationIsOnlyALocalMatchHint(t *testing.T) {
	const link = "https://meeting.example/abc?pwd=private"
	raw := []byte(`{"account":"alice","meetings":[{"id":"m1","seriesId":"weekly","heldAt":"2026-12-28T09:00:00+08:00","title":"周会","joinUrl":"` + link + `"}]}`)
	out, err := result(request{Op: "LIST", ExpectedAccount: "alice", Date: "2026-12-28"}, raw)
	digest := sha256.Sum256([]byte("JOIN\n" + link))
	if err != nil || !strings.Contains(string(out), hex.EncodeToString(digest[:])) || strings.Contains(string(out), "private") || strings.Contains(string(out), "example") {
		t.Fatal("invitation match hint missing or private link in receipt")
	}
}

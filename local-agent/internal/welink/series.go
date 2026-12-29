package welink

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"strings"
	"time"
)

// Only the private adapter can add these fields. Export files are not
// trusted indicators that a meeting has ended or its transcript is final.
type cliMeeting struct {
	meeting
	JoinURL         string  `json:"joinUrl,omitempty"`
	EndedAt         *string `json:"endedAt,omitempty"`
	TranscriptReady bool    `json:"transcriptReady,omitempty"`
}

func parseList(r request, raw []byte) ([]cliMeeting, error) {
	var list struct {
		identity
		Meetings []cliMeeting `json:"meetings"`
	}
	if !decode(raw, &list) || list.Meetings == nil || len(list.Meetings) > 100 {
		return nil, invalid
	}
	if list.Account != r.ExpectedAccount {
		return nil, identityMismatch
	}
	seen := map[string]bool{}
	for _, m := range list.Meetings {
		if !m.valid() || !strings.HasPrefix(m.HeldAt, r.Date+"T") || seen[m.ID] {
			return nil, invalid
		}
		seen[m.ID] = true
	}
	return list.Meetings, nil
}

type SeriesRule struct {
	ID         string    `json:"id"`
	Version    int       `json:"version"`
	SeriesHash string    `json:"seriesHash"`
	Since      time.Time `json:"since"`
}

type ReadyMeeting struct {
	BindingID string `json:"bindingId"`
	Version   int    `json:"version"`
	MeetingID string `json:"meetingId"`
	SeriesID  string `json:"seriesId"`
	Title     string `json:"title"`
	HeldAt    string `json:"heldAt"`
	EndedAt   string `json:"endedAt"`
}

// Only explicitly authorized, completed instances can cross the workstation
// boundary. Never infer a series from a title or guess readiness by duration.
func eligibleMeetings(items []cliMeeting, rules map[string]SeriesRule, now time.Time) []ReadyMeeting {
	var ready []ReadyMeeting
	for _, m := range items {
		if !m.TranscriptReady || m.SeriesID == nil || m.EndedAt == nil || !timePattern.MatchString(*m.EndedAt) {
			continue
		}
		key := sha256.Sum256([]byte("SERIES\n" + *m.SeriesID))
		rule, ok := rules[hex.EncodeToString(key[:])]
		if !ok {
			continue
		}
		start, err := time.Parse(time.RFC3339Nano, m.HeldAt)
		if err != nil || start.Before(rule.Since) {
			continue
		}
		end, err := time.Parse(time.RFC3339Nano, *m.EndedAt)
		if err != nil || !end.After(start) || end.After(now) {
			continue
		}
		ready = append(ready, ReadyMeeting{rule.ID, rule.Version, m.ID, *m.SeriesID, m.Title, m.HeldAt, *m.EndedAt})
	}
	return ready
}

func (c *Connector) ReadyMeetings(ctx context.Context, date string, rules []SeriesRule) ([]ReadyMeeting, error) {
	if c.MeetingSource() != "CLI" || len(rules) == 0 || len(rules) > 100 {
		return nil, denied
	}
	if day, err := time.Parse(time.DateOnly, date); err != nil || day.Year() < 1970 {
		return nil, badInput
	}
	index := make(map[string]SeriesRule, len(rules))
	for _, r := range rules {
		key, err := hex.DecodeString(r.SeriesHash)
		if err != nil || len(key) != sha256.Size || hex.EncodeToString(key) != r.SeriesHash ||
			!jobPattern.MatchString(r.ID) || r.Version < 1 || r.Since.Year() < 1970 || index[r.SeriesHash].ID != "" {
			return nil, badInput
		}
		index[r.SeriesHash] = r
	}
	ctx, cancel := context.WithTimeout(ctx, time.Duration(c.cfg.TimeoutSeconds)*time.Second)
	defer cancel()
	r := request{JobID: probeID(), Op: "LIST", Date: date}
	raw, err := c.authorizedCall(ctx, &r)
	if err != nil {
		return nil, err
	}
	items, err := parseList(r, raw)
	if err != nil {
		return nil, err
	}
	return eligibleMeetings(items, index, time.Now()), nil
}

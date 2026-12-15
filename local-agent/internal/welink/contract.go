package welink

import (
	"bytes"
	"encoding/json"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf16"
	"unicode/utf8"
)

const maxJSON = 512 << 10

var (
	timePattern  = regexp.MustCompile(`^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-](?:(?:0\d|1[0-7]):[0-5]\d|18:00))$`)
	idPattern    = regexp.MustCompile(`^[A-Za-z0-9_.:@-]{1,128}$`)
	aliasPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{1,40}$`)
	jobPattern   = regexp.MustCompile(`(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
)

func validID(id string) bool {
	return id != "." && id != ".." && idPattern.MatchString(id)
}

func validText(s string, maxUnits int) bool {
	if strings.TrimSpace(s) == "" || !utf8.ValidString(s) {
		return false
	}
	for _, r := range s {
		maxUnits -= utf16.RuneLen(r)
		if maxUnits < 0 || (unicode.IsControl(r) && r != '\n' && r != '\r' && r != '\t') {
			return false
		}
	}
	return true
}

func singleLine(s string, limit int) bool {
	return validText(s, limit) && !strings.ContainsAny(s, "\n\r\t")
}

// Reject duplicate keys (including casing aliases), nulls and trailing JSON.
// Never forward the original input or stdout, only typed and validated fields.
func decode(raw []byte, dst any) bool {
	if len(raw) > maxJSON || !utf8.Valid(raw) || !json.Valid(raw) {
		return false
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	return d.Decode(dst) == nil && uniqueValues(json.NewDecoder(bytes.NewReader(raw)), 0)
}

func uniqueValues(d *json.Decoder, depth int) bool {
	t, err := d.Token()
	if err != nil || depth > 5 || t == nil {
		return false
	}
	if t != json.Delim('{') && t != json.Delim('[') {
		return true
	}
	seen := map[string]bool{}
	for d.More() {
		if t == json.Delim('{') {
			key, err := d.Token()
			if err != nil {
				return false
			}
			name := strings.ToLower(key.(string))
			if seen[name] {
				return false
			}
			seen[name] = true
		}
		if !uniqueValues(d, depth+1) {
			return false
		}
	}
	_, err = d.Token()
	return err == nil
}

type request struct {
	JobID           string `json:"jobId"`
	ExpectedAccount string `json:"expectedAccount,omitempty"`
	Op              string `json:"operation"`
	Date            string `json:"date,omitempty"`
	MeetingID       string `json:"meetingId,omitempty"`
	Target          string `json:"target,omitempty"`
	Text            string `json:"text,omitempty"`
}

func (c *Connector) request(jobID, op string, raw []byte) (request, error) {
	r := request{JobID: jobID, Op: op}
	var fields map[string]string
	if !jobPattern.MatchString(jobID) || len(raw) > 32<<10 || !decode(raw, &fields) {
		return r, badInput
	}
	switch op {
	case "LIST":
		r.Date = fields["date"]
		if date, err := time.Parse(time.DateOnly, r.Date); err != nil || date.Year() < 1970 || len(fields) != 1 {
			return r, badInput
		}
	case "IMPORT":
		r.MeetingID = fields["meetingId"]
		if !validID(r.MeetingID) || len(fields) != 1 {
			return r, badInput
		}
	case "SEND":
		alias := fields["target"]
		r.Text = fields["text"]
		if len(fields) != 2 || !aliasPattern.MatchString(alias) || !validText(r.Text, 2000) {
			return r, badInput
		}
		if r.Target = c.cfg.Targets[alias]; r.Target == "" {
			return r, denied
		}
	default:
		return r, denied
	}
	return r, nil
}

type identity struct {
	Account string `json:"account"`
}

type meeting struct {
	ID       string  `json:"id"`
	Title    string  `json:"title"`
	HeldAt   string  `json:"heldAt"`
	SeriesID *string `json:"seriesId,omitempty"`
}
type listing struct {
	Meetings []meeting `json:"meetings"`
}
type transcript struct {
	Text string `json:"text"`
}
type delivery struct {
	Receipt string `json:"receipt"`
}

func (m meeting) valid() bool {
	_, err := time.Parse(time.RFC3339, m.HeldAt)
	return err == nil && timePattern.MatchString(m.HeldAt) && validID(m.ID) && singleLine(m.Title, 200) &&
		(m.SeriesID == nil || validID(*m.SeriesID))
}

func result(r request, raw []byte) (json.RawMessage, error) {
	switch r.Op {
	case "LIST":
		var list struct {
			identity
			listing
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
		return json.Marshal(list.listing)
	case "IMPORT":
		var t struct {
			identity
			transcript
		}
		if !decode(raw, &t) || !validText(t.Text, 60000) {
			return nil, invalid
		}
		if t.Account != r.ExpectedAccount {
			return nil, identityMismatch
		}
		return json.Marshal(t.transcript)
	case "SEND":
		var d struct {
			identity
			delivery
		}
		if !decode(raw, &d) || !validID(d.Receipt) || d.Account != r.ExpectedAccount {
			return nil, uncertain
		}
		return json.Marshal(d.delivery)
	}
	return nil, denied
}

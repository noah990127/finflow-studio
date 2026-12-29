package welink

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf16"
	"unicode/utf8"
)

const maxJSON = 512 << 10

// ProtocolV1 belongs only to the private, local adapter interface. It is
// independent of the version of the web device API and the release number.
const ProtocolV1 = "welink-cli/v1"

var ErrProtocol = &Error{Code: "INCOMPATIBLE_PROTOCOL", Message: "本机 WeLink 适配器协议版本或操作不兼容，请核对配置和适配器版本"}

var (
	timePattern   = regexp.MustCompile(`^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-](?:(?:0\d|1[0-7]):[0-5]\d|18:00))$`)
	idPattern     = regexp.MustCompile(`^[A-Za-z0-9_.:@-]{1,128}$`)
	aliasPattern  = regexp.MustCompile(`^[A-Za-z0-9_-]{1,40}$`)
	minuteKeyword = regexp.MustCompile(`^[\p{L}\p{N}][\p{L}\p{N} _.-]{1,63}$`)
	jobPattern    = regexp.MustCompile(`(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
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
	Protocol           string `json:"protocol,omitempty"`
	RequestAttestation bool   `json:"requestAttestation,omitempty"` // Only the explicitly authorized series path.
	JobID              string `json:"jobId"`
	ExpectedAccount    string `json:"expectedAccount,omitempty"`
	Op                 string `json:"operation"`
	Date               string `json:"date,omitempty"`
	Keyword            string `json:"keyword,omitempty"`
	MeetingID          string `json:"meetingId,omitempty"`
	Target             string `json:"target,omitempty"`
	Text               string `json:"text,omitempty"`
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
	case "MINUTES":
		if !c.supportsMinutes() {
			return r, denied
		}
		r.Keyword = fields["keyword"]
		if len(fields) != 1 || !minuteKeyword.MatchString(r.Keyword) || strings.TrimSpace(r.Keyword) != r.Keyword {
			return r, badInput
		}
	case "IMPORT":
		r.MeetingID = fields["meetingId"]
		_, r.RequestAttestation = fields["automatic"]
		if !validID(r.MeetingID) || (!r.RequestAttestation && len(fields) != 1) ||
			(r.RequestAttestation && (fields["automatic"] != "1" || len(fields) != 2 || c.MeetingSource() != "CLI")) {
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

// Only IDENTITY may reply with local protocol details. Declaring an extra
// operation can never grant it. Commands and targets still come from the
// exact approved profile, never the adapter's response.
func (c *Connector) checkIdentity(raw []byte) error {
	return c.checkIdentityFor(raw, "")
}

func (c *Connector) checkIdentityFor(raw []byte, requested string) error {
	var active identity
	if c.Protocol() == ProtocolV1 {
		var reply struct {
			identity
			Protocol   string   `json:"protocol"`
			Operations []string `json:"operations"`
		}
		if !decode(raw, &reply) || reply.Protocol != ProtocolV1 || len(reply.Operations) > 4 {
			return ErrProtocol
		}
		supported := make(map[string]bool)
		for _, op := range reply.Operations {
			if supported[op] || (op != "LIST" && op != "IMPORT" && op != "SEND" && op != "MINUTES") {
				return ErrProtocol
			}
			supported[op] = true
		}
		// Older adapters may omit this read-only extension. That must not
		// break an existing pairing, LIST, IMPORT or SEND.
		if requested == "MINUTES" && !supported[requested] {
			return ErrProtocol
		}
		for cmd := range c.cfg.Commands {
			if cmd != "IDENTITY" && cmd != "MINUTES" && !supported[cmd] {
				return ErrProtocol
			}
		}
		active = reply.identity
	} else if !decode(raw, &active) {
		return identityMismatch
	}
	if active.Account != c.cfg.ExpectedAccount {
		return identityMismatch
	}
	return nil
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
		items, err := parseList(r, raw)
		if err != nil {
			return nil, err
		}
		// The private adapter may know the exact invitation for an opaque link.
		// Never open the link or include its password or URL in a receipt.
		type row struct {
			meeting
			JoinHash string `json:"joinHash,omitempty"`
		}
		list := struct {
			Meetings []row `json:"meetings"`
		}{Meetings: make([]row, 0, len(items))}
		for _, item := range items {
			entry := row{meeting: item.meeting}
			if link := strings.TrimSpace(item.JoinURL); singleLine(link, 2000) {
				digest := sha256.Sum256([]byte("JOIN\n" + link))
				entry.JoinHash = hex.EncodeToString(digest[:])
			}
			list.Meetings = append(list.Meetings, entry)
		}
		return json.Marshal(list)
	case "MINUTES":
		// Only a bounded excerpt of authorized, published minutes. Never
		// forward transcript attestations or account fields in the receipt.
		var excerpt struct {
			identity
			Text string `json:"text"`
		}
		if !decode(raw, &excerpt) || !validText(excerpt.Text, 3000) {
			return nil, invalid
		}
		if excerpt.Account != r.ExpectedAccount {
			return nil, identityMismatch
		}
		return json.Marshal(map[string]string{"text": excerpt.Text})
	case "IMPORT":
		var t struct {
			identity
			transcript
			Attestation string `json:"attestation"`
		}
		if !decode(raw, &t) || !validText(t.Text, 60000) {
			return nil, invalid
		}
		if t.Account != r.ExpectedAccount {
			return nil, identityMismatch
		}
		if r.RequestAttestation && validEnvelope(t.Attestation) {
			return json.Marshal(struct {
				transcript
				Attestation string `json:"attestation"`
			}{t.transcript, t.Attestation})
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

// The trusted enterprise service signs the finalized transcript. The desktop
// never signs or interprets claims. An absent or malformed envelope leaves
// only a private draft; the server verifies authority before any assignment.
func validEnvelope(value string) bool {
	if len(value) > 65536 || strings.ContainsAny(value, "\r\n") {
		return false
	}
	body, sig, ok := strings.Cut(value, ".")
	if !ok || body == "" || len(sig) != 86 {
		return false
	}
	encoding := base64.RawURLEncoding.Strict()
	if _, err := encoding.DecodeString(body); err != nil {
		return false
	}
	key, err := encoding.DecodeString(sig)
	return err == nil && len(key) == 64
}

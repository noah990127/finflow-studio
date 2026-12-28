package welink

import (
	"databuddy/local-agent/internal/desktoptest"

	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
	"time"
)

const (
	testID        = "c61562aa-e345-4c16-8ef7-1a489e7bd2ab"
	dateRequest   = `{"date":"2026-03-15"}`
	importRequest = `{"meetingId":"m1"}`
	sendRequest   = `{"target":"review","text":"正文 $(unexpanded)"}`
	sample        = `{"id":"m1","heldAt":"2026-03-15T01:00:00+08:00","title":"讨论","text":"private"}`
)

func write(t *testing.T, dir, name, content string) string {
	t.Helper()
	path := filepath.Join(dir, name)
	if err := os.WriteFile(path, []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
	return path
}

func load(t *testing.T, cfg config) *Connector {
	t.Helper()
	raw, err := json.Marshal(cfg)
	if err != nil {
		t.Fatal(err)
	}
	c, err := Load(write(t, t.TempDir(), "connection.json", string(raw)))
	if err != nil {
		t.Fatal(err)
	}
	if c.ConfigDigest() != sha256.Sum256(raw) {
		t.Fatal("config digest mismatch")
	}
	return c
}

func execute(t *testing.T, c *Connector, op, input string, want error) string {
	t.Helper()
	data, err := c.Execute(context.Background(), testID, op, []byte(input))
	if !errors.Is(err, want) || (want != nil && len(data) != 0) {
		t.Fatalf("operation %s returned %v and %d bytes, want %v", op, err, len(data), want)
	}
	return string(data)
}

func TestExports(t *testing.T) {
	dir := t.TempDir()
	c := load(t, config{ExportDir: dir})
	if !slices.Equal(c.Capabilities(), []string{"LIST", "IMPORT"}) || len(c.Targets()) != 0 {
		t.Fatal("unexpected permissions")
	}
	if got := execute(t, c, "LIST", dateRequest, nil); got != `{"meetings":[]}` {
		t.Fatal(got)
	}
	write(t, dir, "meeting.json", sample)
	name := "2026-03-15_1430_研发_周会.txt"
	write(t, dir, name, "\ufeff第一行\r\n第二行")
	write(t, dir, "2026-03-16_0900_Other.txt", "different day")
	write(t, dir, "ignore.md", "ignored")
	raw := execute(t, c, "LIST", dateRequest, nil)
	var l listing
	if !decode([]byte(raw), &l) || len(l.Meetings) != 2 || strings.Contains(raw, "private") || strings.Contains(raw, dir) || strings.Contains(raw, "seriesId") {
		t.Fatal("wrong metadata")
	}
	if got := execute(t, c, "IMPORT", importRequest, nil); got != `{"text":"private"}` {
		t.Fatal(got)
	}
	var selected string
	for _, m := range l.Meetings {
		if m.Title == "研发_周会" {
			selected = fmt.Sprintf(`{"meetingId":"%s"}`, m.ID)
		}
	}
	if got := execute(t, c, "IMPORT", selected, nil); got != `{"text":"第一行\r\n第二行"}` {
		t.Fatal(got)
	}
	write(t, dir, name, "changed")
	execute(t, c, "IMPORT", selected, notFound)
	write(t, dir, "duplicate.json", sample)
	execute(t, c, "IMPORT", importRequest, invalid)
	execute(t, c, "LIST", dateRequest, invalid)
}

func TestExportSeries(t *testing.T) {
	dir := t.TempDir()
	c := load(t, config{ExportDir: dir})
	series := "Ab_:.-@1" + strings.Repeat("x", 120)
	for _, id := range []string{"m1", "m2"} {
		write(t, dir, id+".json", fmt.Sprintf(`{"id":"%s","title":"周会","heldAt":"2026-03-15T01:00:00Z","seriesId":"%s","text":"private-%s"}`, id, series, id))
	}
	raw := execute(t, c, "LIST", dateRequest, nil)
	var l listing
	if !decode([]byte(raw), &l) || len(l.Meetings) != 2 || strings.Contains(raw, "private") {
		t.Fatal("wrong series metadata")
	}
	for i, m := range l.Meetings {
		if m.ID != fmt.Sprintf("m%d", i+1) || m.SeriesID == nil || *m.SeriesID != series {
			t.Fatal("lost meeting ID or series ID")
		}
	}
	if got := execute(t, c, "IMPORT", importRequest, nil); got != `{"text":"private-m1"}` {
		t.Fatal(got)
	}
	execute(t, c, "IMPORT", `{"meetingId":"m1","seriesId":"weekly"}`, badInput)
	execute(t, c, "IMPORT", `{"seriesId":"weekly"}`, badInput)
	execute(t, c, "LIST", `{"date":"2026-03-15","seriesId":"weekly"}`, badInput)
}

func TestRejectInvalidSeries(t *testing.T) {
	r := request{Op: "LIST", Date: "2026-03-15", ExpectedAccount: "here"}
	for _, value := range []string{
		`null`, `""`, `" "`, `"."`, `".."`, `"x/y"`, `" x"`, `"会议"`, `42`, `{}`,
		`"` + strings.Repeat("x", 129) + `"`, `"weekly","SeriesId":"other"`,
	} {
		fields := `"id":"m1","title":"周会","heldAt":"2026-03-15T01:00:00Z","seriesId":` + value
		if _, ok := parseExport("meeting.json", ".json", []byte(`{`+fields+`,"text":"private"}`)); ok {
			t.Errorf("export accepted series ID %s", value)
		}
		if out, err := result(r, []byte(`{"account":"here","meetings":[{`+fields+`}]}`)); err != invalid || len(out) != 0 {
			t.Errorf("CLI accepted series ID %s", value)
		}
	}
}

func TestRejectInvalidData(t *testing.T) {
	c := load(t, config{ExportDir: t.TempDir()})
	for _, input := range []string{`{"meetingId":".."}`, `{"meetingId":"../outside"}`, `{"meetingId":"m1","path":"/etc"}`, `{"meetingId":"m1","meetingId":"m2"}`, `{"meetingId":"m1"}{}`} {
		execute(t, c, "IMPORT", input, badInput)
	}
	execute(t, c, "LIST", `{"date":"2026-02-30"}`, badInput)
	execute(t, c, "LIST", `{"date":"2026-02-01","argv":["--all"]}`, badInput)
	execute(t, c, "SEND", sendRequest, denied)
	execute(t, c, "EXEC", "{}", denied)
	if _, err := c.Execute(context.Background(), "injected", "LIST", []byte(dateRequest)); err != badInput {
		t.Fatal(err)
	}
	for _, raw := range []string{`{"meetings":null}`, `{"account":"here","meetings":[{"id":"m","title":"t","heldAt":"invalid"}]}`, `{"meetings":[],"stderr":"private"}`, `{"meetings":[],"Meetings":[]}`} {
		if _, err := result(request{Op: "LIST", ExpectedAccount: "here"}, []byte(raw)); err != invalid {
			t.Fatal(raw)
		}
	}
	for _, raw := range []string{`{"text":" "}`, `{"text":"\u0000"}`, `{"text":"private","token":"do not send"}`, `{"account":"here","text":"private","seriesId":"weekly"}`, `{"text":"` + strings.Repeat("😀", 30001) + `"}`} {
		if _, err := result(request{Op: "IMPORT", ExpectedAccount: "here"}, []byte(raw)); err != invalid {
			t.Fatal("unexpected transcript")
		}
	}
	if _, err := result(request{Op: "IMPORT", ExpectedAccount: "here"}, []byte(`{"account":"here","text":"`+strings.Repeat("😀", 30000)+`"}`)); err != nil {
		t.Fatal(err)
	}
}

func TestExportLimits(t *testing.T) {
	dir := t.TempDir()
	c := load(t, config{ExportDir: dir})
	for n := 0; n < 101; n++ {
		write(t, dir, fmt.Sprintf("2026-03-15_0900_%d.txt", n), "transcript")
	}
	execute(t, c, "LIST", dateRequest, invalid)
	oversized := t.TempDir()
	write(t, oversized, "2026-03-15_1300_Title.txt", strings.Repeat("a", maxJSON+1))
	execute(t, load(t, config{ExportDir: oversized}), "LIST", dateRequest, invalid)
}

func TestNoHardlinks(t *testing.T) {
	dir := t.TempDir()
	path := write(t, t.TempDir(), "outside.json", sample)
	if err := os.Link(path, filepath.Join(dir, "meeting.json")); err != nil {
		t.Skip("hardlinks unsupported")
	}
	execute(t, load(t, config{ExportDir: dir}), "IMPORT", importRequest, failed)
}

func TestNoLinkTraversal(t *testing.T) {
	dir := t.TempDir()
	other := t.TempDir()
	path := write(t, other, "outside.json", sample)
	if err := os.Symlink(path, filepath.Join(dir, "link.json")); err != nil {
		t.Skip("symlinks not supported")
	}
	c := load(t, config{ExportDir: dir})
	execute(t, c, "IMPORT", importRequest, notFound)
	link := filepath.Join(t.TempDir(), "alias")
	if err := os.Symlink(other, link); err != nil {
		t.Fatal(err)
	}
	if err := (&Connector{cfg: config{ExportDir: link}}).validate(); err == nil {
		t.Fatal("symlinked root accepted")
	}
	if err := os.Rename(dir, dir+".bak"); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(other, dir); err != nil {
		t.Fatal(err)
	}
	execute(t, c, "IMPORT", importRequest, failed)
}

func TestConfig(t *testing.T) {
	dir := t.TempDir()
	for _, raw := range []string{`{}`, `{"exportDir":"../other"}`, `{"token":"secret"}`, `{"commands":{"EXEC":["a"]}}`, `{"exportDir":"x","exportDir":"y"}`} {
		if _, err := Load(write(t, dir, "config", raw)); err == nil || strings.Contains(err.Error(), "secret") {
			t.Fatal("unsafe config")
		}
	}
	script := write(t, dir, "cli", "#!/bin/sh\necho fail")
	if err := os.Chmod(script, 0700); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{"cli", "/bin/sh", script} {
		if _, ok := executable(path); ok {
			t.Fatal("unsafe executable")
		}
	}
	for _, cfg := range []config{
		{ExportDir: dir, Targets: map[string]string{"demo": "real"}},
		{ExportDir: dir, Commands: map[string][]string{"SEND": {"send"}}},
		{ExportDir: dir, Commands: map[string][]string{"LIST": {"list"}}},
		{ExportDir: dir, TimeoutSeconds: 91},
	} {
		if err := (&Connector{cfg: cfg}).validate(); err == nil {
			t.Fatal("unsafe config accepted")
		}
	}
	if runtime.GOOS != "windows" {
		raw, _ := json.Marshal(cliConfig(t, "ok"))
		conf := write(t, dir, "private", string(raw))
		if err := os.Chmod(conf, 0644); err != nil {
			t.Fatal(err)
		}
		if _, err := Load(conf); err == nil {
			t.Fatal("non-private send config accepted")
		}
	}
}

func cliConfig(t *testing.T, action string) config {
	path, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	return config{Executable: path, ExpectedAccount: "corp:alice", Commands: map[string][]string{
		"IDENTITY": {"test-cli", "IDENTITY", action},
		"LIST":     {"test-cli", "LIST", action},
		"IMPORT":   {"test-cli", "IMPORT", action},
		"SEND":     {"test-cli", "SEND", action},
	}, Targets: map[string]string{"review": "local@company", "backup": "second@company"}}
}

// Run the test binary itself as a native subprocess so stdin, fixed argv,
// cancellation, exit status and environment isolation exercise the real runner.
func TestMain(m *testing.M) {
	if len(os.Args) == 2 && (os.Args[1] == "login" || os.Args[1] == "identity" || os.Args[1] == "list" || os.Args[1] == "import" || os.Args[1] == "minutes") {
		os.Exit(runTestCLI(strings.ToUpper(os.Args[1]), "versioned"))
	}
	if len(os.Args) == 4 && os.Args[1] == "test-cli" {
		os.Exit(runTestCLI(os.Args[2], os.Args[3]))
	}
	os.Exit(desktoptest.Run(m))
}

func runTestCLI(op, action string) int {
	raw, err := io.ReadAll(os.Stdin)
	var r request
	if err != nil || !decode(raw, &r) || r.Op != op || !jobPattern.MatchString(r.JobID) || os.Getenv("ADAPTER_SENSITIVE") != "" {
		return 2
	}
	if action == "versioned" && r.Protocol != "welink-cli/v1" {
		return 9
	}
	if op == "LOGIN" && action == "versioned" && r.ExpectedAccount == "" && r.Text == "" {
		return 0
	}
	if op == "IDENTITY" {
		if r.ExpectedAccount != "" || r.Target != "" || r.Date != "" || r.MeetingID != "" || r.Text != "" || r.Keyword != "" {
			return 7
		}
		if action == "identity-failed" {
			fmt.Print(`{"account":"corp:alice"}`)
			return 9
		}
		if action == "versioned" {
			fmt.Print(`{"account":"corp:alice","protocol":"welink-cli/v1","operations":["IMPORT","LIST","SEND","MINUTES"]}`)
		} else if action == "old-v1" {
			fmt.Print(`{"account":"corp:alice","protocol":"welink-cli/v1","operations":["IMPORT","LIST","SEND"]}`)
		} else if action == "wrong-account" {
			fmt.Print(`{"account":"corp:bob"}`)
		} else {
			fmt.Print(`{"account":"corp:alice"}`)
		}
		return 0
	}
	if r.ExpectedAccount != "corp:alice" {
		return 8
	}
	switch action {
	case "switched":
		if op == "SEND" {
			fmt.Print(`{"account":"corp:bob","receipt":"ack"}`)
		} else {
			fmt.Print(`{"account":"corp:bob","text":"hidden"}`)
		}

	case "late":
		time.Sleep(30 * time.Second)
	case "overflow":
		fmt.Print(strings.Repeat("x", maxJSON+1))
	case "bad-receipt":
		fmt.Print(`{"account":"corp:alice","receipt":"bad receipt"}`)
	case "failed":
		fmt.Fprintln(os.Stderr, "do-not-forward")
		fmt.Print(`{"account":"corp:alice","receipt":"ignored"}`)
		return 3
	case "ok", "versioned":
		switch op {
		case "LIST":
			if r.Date != "2026-03-15" {
				return 4
			}
			fmt.Print(`{"account":"corp:alice","meetings":[{"id":"m1","title":"会议","heldAt":"2026-03-15T02:00:00Z","seriesId":"weekly"},{"id":"m2","title":"会议","heldAt":"2026-03-15T03:00:00Z"}]}`)
		case "MINUTES":
			var fields map[string]string
			if !decode(raw, &fields) || len(fields) != 5 || r.Keyword != "研发计划 A_1.0-2" || r.Protocol != ProtocolV1 {
				return 10
			}
			fmt.Print(`{"account":"corp:alice","text":"已发布纪要摘录"}`)
		case "IMPORT":
			if r.MeetingID != "m1" {
				return 5
			}
			fmt.Print(`{"account":"corp:alice","text":"转写"}`)
		case "SEND":
			if r.Target != "local@company" || r.Text != "正文 $(unexpanded)" {
				return 6
			}
			fmt.Print(`{"account":"corp:alice","receipt":"ack-01"}`)
		}
	}
	return 0
}

func TestVersionedAdapterNeverWidensTheLocalGrant(t *testing.T) {
	protocol := ProtocolV1
	cfg := cliConfig(t, "versioned")
	cfg.Protocol = &protocol
	c := load(t, cfg)
	if c.VerifyPairing(t.Context()) != nil {
		t.Fatal("versioned identity rejected")
	}
	if got := execute(t, c, "SEND", sendRequest, nil); got != `{"receipt":"ack-01"}` {
		t.Fatal(got)
	}
	delete(cfg.Commands, "SEND")
	cfg.Targets = nil
	c = load(t, cfg)
	if !slices.Equal(c.Capabilities(), []string{"LIST", "IMPORT"}) {
		t.Fatal("adapter controls advertised operations")
	}
	execute(t, c, "SEND", sendRequest, denied)
	execute(t, c, "LIST", dateRequest, nil)
	if got := execute(t, c, "IMPORT", importRequest, nil); got != `{"text":"转写"}` {
		t.Fatal(got)
	}
	execute(t, c, "LIST", `{"date":"2026-03-15","protocol":"welink-cli/v1"}`, badInput)
}

func TestVersionedIdentityRejectsDowngradeAndExtraData(t *testing.T) {
	protocol := ProtocolV1
	cfg := cliConfig(t, "ok")
	cfg.Protocol = &protocol
	c := load(t, cfg)
	if err := c.VerifyPairing(t.Context()); err != ErrProtocol {
		t.Fatal("legacy adapter accepted as versioned", err)
	}
	execute(t, c, "LIST", dateRequest, ErrProtocol)
	execute(t, c, "IMPORT", importRequest, ErrProtocol)
	execute(t, c, "SEND", sendRequest, ErrProtocol)
	for _, raw := range []string{
		`{"account":"corp:alice","protocol":"welink-cli/v2","operations":["LIST","IMPORT","SEND"]}`,
		`{"account":"corp:alice","protocol":"welink-cli/v1","operations":["LIST","IMPORT"]}`,
		`{"account":"corp:alice","protocol":"welink-cli/v1","operations":["LIST","LIST","SEND"]}`,
		`{"account":"corp:alice","protocol":"welink-cli/v1","operations":["LIST","IMPORT","EXEC"]}`,
		`{"account":"corp:alice","protocol":"welink-cli/v1","operations":["LIST","IMPORT","SEND"],"token":"test"}`,
	} {
		if err := c.checkIdentity([]byte(raw)); err != ErrProtocol {
			t.Fatal("expected rejection", err)
		}
	}
	if err := c.checkIdentity([]byte(`{"account":"corp:bob","protocol":"welink-cli/v1","operations":["LIST","IMPORT","SEND"]}`)); err != identityMismatch {
		t.Fatal("protocol must not bypass identity check")
	}
	for _, value := range []string{"", "welink-cli/v2"} {
		cfg.Protocol = &value
		if err := (&Connector{cfg: cfg}).validate(); err != ErrProtocol {
			t.Fatal("unsupported local protocol accepted", err)
		}
	}
}

func TestPairingSourceAndIdentity(t *testing.T) {
	t.Setenv("ADAPTER_SENSITIVE", "must stay local")
	exports := load(t, config{ExportDir: t.TempDir()})
	if exports.MeetingSource() != "EXPORT" || exports.VerifyPairing(t.Context()) != nil {
		t.Fatal("folder-only grant should work without a CLI")
	}
	for _, tc := range []struct {
		action string
		want   error
	}{{"ok", nil}, {"wrong-account", identityMismatch}, {"identity-failed", failed}} {
		cfg := cliConfig(t, tc.action)
		for _, source := range []string{"CLI", "EXPORT"} {
			if source == "EXPORT" {
				cfg.ExportDir = t.TempDir()
				delete(cfg.Commands, "LIST")
				delete(cfg.Commands, "IMPORT")
			}
			c := load(t, cfg)
			if c.MeetingSource() != source {
				t.Fatal("incorrect meeting route for", source)
			}
			if err := c.VerifyPairing(t.Context()); err != tc.want {
				t.Fatalf("%s %s: got %v, want %v", source, tc.action, err, tc.want)
			}
		}
	}
}

func TestNativeCLI(t *testing.T) {
	t.Setenv("ADAPTER_SENSITIVE", "must stay local")
	c := load(t, cliConfig(t, "ok"))
	if !slices.Equal(c.Targets(), []string{"backup", "review"}) || !slices.Contains(c.Capabilities(), "SEND") {
		t.Fatal("bad capabilities")
	}
	if got := execute(t, c, "LIST", dateRequest, nil); got != `{"meetings":[{"id":"m1","title":"会议","heldAt":"2026-03-15T02:00:00Z","seriesId":"weekly"},{"id":"m2","title":"会议","heldAt":"2026-03-15T03:00:00Z"}]}` {
		t.Fatal(got)
	}
	if got := execute(t, c, "IMPORT", importRequest, nil); got != `{"text":"转写"}` {
		t.Fatal(got)
	}
	if got := execute(t, c, "SEND", sendRequest, nil); got != `{"receipt":"ack-01"}` {
		t.Fatal(got)
	}
	execute(t, c, "SEND", `{"target":"unknown","text":"text"}`, denied)
	execute(t, c, "SEND", `{"target":"review","text":"`+strings.Repeat("😀", 1001)+`"}`, badInput)
	execute(t, c, "SEND", `{"target":"review","text":"message","args":["--override"]}`, badInput)
}

func TestAccountBinding(t *testing.T) {
	cfg := cliConfig(t, "ok")
	cfg.ExpectedAccount = ""
	if err := (&Connector{cfg: cfg}).validate(); err == nil {
		t.Fatal("missing account accepted")
	}
	cfg = cliConfig(t, "ok")
	delete(cfg.Commands, "IDENTITY")
	if err := (&Connector{cfg: cfg}).validate(); err == nil {
		t.Fatal("missing probe accepted")
	}
	c := load(t, cliConfig(t, "wrong-account"))
	execute(t, c, "LIST", dateRequest, identityMismatch)
	execute(t, c, "IMPORT", importRequest, identityMismatch)
	execute(t, c, "SEND", sendRequest, identityMismatch)
	execute(t, load(t, cliConfig(t, "switched")), "IMPORT", importRequest, identityMismatch)
}

func TestSendIsUncertainAfterStart(t *testing.T) {
	for _, action := range []string{"late", "overflow", "bad-receipt", "failed", "empty", "switched"} {
		t.Run(action, func(t *testing.T) {
			cfg := cliConfig(t, action)
			if action == "late" {
				cfg.TimeoutSeconds = 3
			}
			c := load(t, cfg)
			execute(t, c, "SEND", sendRequest, uncertain)
			if !uncertain.Ambiguous {
				t.Fatal("must not retry")
			}
		})
	}
	execute(t, load(t, cliConfig(t, "failed")), "LIST", dateRequest, failed)
	execute(t, load(t, cliConfig(t, "overflow")), "LIST", dateRequest, invalid)
}

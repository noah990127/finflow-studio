package welink

import (
	"crypto/sha256"
	"encoding/json"
	"os"
	"slices"
	"strings"
	"testing"
)

const minutesInput = `{"keyword":"研发计划 A_1.0-2"}`

func TestMinutesOptInAndAdapterIdentity(t *testing.T) {
	protocol := ProtocolV1
	cfg := cliConfig(t, "versioned")
	cfg.Protocol = &protocol
	c := load(t, cfg)
	if c.CanReadMinutes("corp:alice") {
		t.Fatal("adapter operations cannot enable an unconfigured command")
	}
	execute(t, c, "MINUTES", minutesInput, denied)
	cfg.Commands["MINUTES"] = []string{"test-cli", "MINUTES", "versioned"}
	c = load(t, cfg)
	if !c.CanReadMinutes("corp:alice") || c.CanReadMinutes("corp:bob") || slices.Contains(c.Capabilities(), "MINUTES") {
		t.Fatal("minutes must be private to the paired actor and separate from pairing capabilities")
	}
	if got := execute(t, c, "MINUTES", minutesInput, nil); got != `{"text":"已发布纪要摘录"}` {
		t.Fatal("wrong minutes projection")
	}

	shared := cfg
	shared.ExpectedAccount = "default"
	blocked := load(t, shared)
	execute(t, blocked, "MINUTES", minutesInput, denied)
	if blocked.CanReadMinutes("default") {
		t.Fatal("default account enabled minutes")
	}
	// A successful legacy probe allows the original workflow only.
	cfg.Commands["IDENTITY"][2] = "old-v1"
	c = load(t, cfg)
	if err := c.VerifyPairing(t.Context()); err != nil {
		t.Fatal("older adapter pairing broken", err)
	}
	execute(t, c, "LIST", dateRequest, nil)
	execute(t, c, "MINUTES", minutesInput, ErrProtocol)
	cfg.Commands["IDENTITY"][2] = "versioned"
	cfg.Commands["MINUTES"][2] = "switched"
	execute(t, load(t, cfg), "MINUTES", minutesInput, identityMismatch)
	cfg.Protocol = nil
	if err := (&Connector{cfg: cfg}).validate(); err != ErrProtocol {
		t.Fatal("pre-versioned adapter enabled minutes")
	}
	cfg.Protocol = &protocol
	cfg.ExportDir = t.TempDir()
	delete(cfg.Commands, "LIST")
	delete(cfg.Commands, "IMPORT")
	if err := (&Connector{cfg: cfg}).validate(); err != ErrProtocol {
		t.Fatal("export mode enabled minutes")
	}
	execute(t, load(t, config{ExportDir: cfg.ExportDir}), "MINUTES", minutesInput, denied)
}

func TestManagedMinutesKeepGrantAndRecheckTrust(t *testing.T) {
	path, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	intact := true
	c, err := Managed(t.Context(), path, nil, "corp:alice", func() bool { return intact })
	if err != nil {
		t.Fatal(err)
	}
	v1 := ProtocolV1
	before, err := json.Marshal(config{Protocol: &v1, Executable: path, ExpectedAccount: "corp:alice", TimeoutSeconds: 25,
		Commands: map[string][]string{"IDENTITY": {"identity"}, "LIST": {"list"}, "IMPORT": {"import"}}})
	if err != nil || c.ConfigDigest() != sha256.Sum256(before) || !c.CanReadMinutes("corp:alice") {
		t.Fatal("optional extension changed paired config")
	}
	execute(t, c, "MINUTES", minutesInput, nil)
	execute(t, c, "MINUTES", `{"keyword":"研发计划","command":"import"}`, badInput)
	intact = false
	execute(t, c, "MINUTES", minutesInput, failed)
	intact = true
	t.Setenv("DATABUDDY_SERVER", "java-api")
	execute(t, c, "MINUTES", minutesInput, ErrDesktop)
}

func TestMinutesRejectBroaderInputsAndInvalidOutput(t *testing.T) {
	v1 := ProtocolV1
	cfg := cliConfig(t, "versioned")
	cfg.Protocol = &v1
	cfg.Commands["MINUTES"] = []string{"test-cli", "MINUTES", "versioned"}
	c := load(t, cfg)
	for _, in := range []string{
		`{}`, `{"keyword":"周"}`, `{"keyword":"--all"}`, `{"keyword":"研发\n会议"}`, `{"keyword":"研发*"}`,
		`{"keyword":"研发","expectedAccount":"corp:bob"}`, `{"keyword":"研发","keyword":"周会"}`,
		`{"keyword":"研发","argv":["all"]}`, `{"keyword":"研发","meetingId":"m1"}`, `{"keyword":"研发;exec"}`,
		`{"keyword":"` + strings.Repeat("会", 65) + `"}`,
	} {
		execute(t, c, "MINUTES", in, badInput)
	}
	r := request{Op: "MINUTES", ExpectedAccount: "corp:alice"}
	for _, out := range []string{
		`{"account":"corp:alice","text":"  "}`, `{"account":"corp:alice","text":"private","attestation":"forbidden"}`,
		`{"account":"corp:alice","text":"ok","transcript":"raw"}`, `{"account":"corp:alice","text":"ok","token":"secret"}`,
		`{"account":"corp:alice","text":"ok","Text":"two"}`, `{"account":"corp:alice","text":"` + strings.Repeat("😀", 1500) + `x"}`,
	} {
		if got, err := result(r, []byte(out)); err != invalid || len(got) != 0 {
			t.Fatal("accepted invalid excerpt")
		}
	}
	if _, err := result(r, []byte(`{"account":"corp:alice","text":"`+strings.Repeat("😀", 1500)+`"}`)); err != nil {
		t.Fatal("rejected valid excerpt at UTF-16 boundary", err)
	}
}

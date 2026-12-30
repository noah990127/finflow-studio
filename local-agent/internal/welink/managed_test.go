package welink

import (
	"crypto/sha256"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func TestManagedAdapterBindsIdentityAndCapabilities(t *testing.T) {
	path, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	intact := true
	verify := func() bool { return intact }
	c, err := Managed(t.Context(), path, nil, "", verify)
	if err != nil {
		t.Fatal(err)
	}
	_, account, _ := c.LocalSettings()
	if account != "corp:alice" || c.MeetingSource() != "CLI" || len(c.Targets()) != 0 {
		t.Fatal("invalid managed discovery")
	}
	execute(t, c, "LIST", dateRequest, nil)
	execute(t, c, "IMPORT", importRequest, nil)
	execute(t, c, "SEND", sendRequest, denied)
	same, err := Managed(t.Context(), path, nil, account, verify)
	if err != nil || same.ConfigDigest() != c.ConfigDigest() {
		t.Fatal("upgrade lost stable grant")
	}
	changed, err := Managed(t.Context(), path, []string{"ops"}, account, verify)
	if err != nil || changed.ConfigDigest() == c.ConfigDigest() {
		t.Fatal("target change retained grant")
	}
	wrong, err := Managed(t.Context(), path, nil, "corp:bob", verify)
	if err != nil || wrong.ConfigDigest() == c.ConfigDigest() {
		t.Fatal("actor change retained grant")
	}
	execute(t, wrong, "LIST", dateRequest, identityMismatch)
	intact = false
	execute(t, c, "LIST", dateRequest, failed)
	t.Setenv("DATABUDDY_SERVER", "java-api")
	if _, err := Managed(t.Context(), path, nil, "", verify); err != ErrDesktop {
		t.Fatal("server path accepted")
	}
}

func TestManagedDesktopSlotMigration(t *testing.T) {
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	binary, err := os.ReadFile(exe)
	if err != nil {
		t.Fatal(err)
	}
	root := filepath.Join(t.TempDir(), "Desktop")
	adapter := func(slot string) string {
		path := filepath.Join(root, slot, "enterprise", "adapter.exe")
		if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, binary, 0700); err != nil {
			t.Fatal(err)
		}
		return path
	}
	a, b := adapter("app"), adapter("app-b")
	intact := true
	connect := func(path, actor string, aliases ...string) *Connector {
		c, err := Managed(t.Context(), path, aliases, actor, func() bool { return intact })
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	// Independently use the exact pre-migration approval encoding.
	grant := func(cfg config) [32]byte {
		raw, err := json.Marshal(cfg)
		if err != nil {
			t.Fatal(err)
		}
		return sha256.Sum256(raw)
	}
	old, next := connect(a, "corp:alice", "ops"), connect(b, "corp:alice", "ops")
	before, after := grant(old.cfg), grant(next.cfg)
	if before == after || !next.MatchesPreviousDesktopSlot(a, before) || !old.MatchesPreviousDesktopSlot(b, after) {
		t.Fatal("identical authorization did not survive a verified slot switch")
	}
	if next.ConfigDigest() != after || grant(next.cfg) != after || next.cfg.Executable != b {
		t.Fatal("migration rewrote the live connector")
	}
	for _, changed := range []*Connector{
		connect(b, "corp:bob", "ops"),
		connect(b, "corp:alice"),
		connect(b, "corp:alice", "ops", "finance"),
		connect(b, "corp:alice", "review"),
		load(t, next.cfg), nil,
	} {
		if changed.MatchesPreviousDesktopSlot(a, before) {
			t.Fatal("accepted a different actor, target set or unmanaged connector")
		}
	}
	for _, path := range []string{
		b, "", "app/enterprise/adapter.exe",
		filepath.Join(root, "app-c", "enterprise", "adapter.exe"),
		filepath.Join(root, "app", "enterprise", "other.exe"),
		filepath.Join(filepath.Dir(root), "other", "Desktop", "app", "enterprise", "adapter.exe"),
		filepath.Join(root, "other") + string(os.PathSeparator) + filepath.FromSlash("../app/enterprise/adapter.exe"),
	} {
		cfg := old.cfg
		cfg.Executable = path
		if next.MatchesPreviousDesktopSlot(path, grant(cfg)) {
			t.Fatal("accepted a non-sibling or noncanonical path")
		}
	}
	changed := old.cfg
	changed.TimeoutSeconds++
	if next.MatchesPreviousDesktopSlot(a, grant(changed)) || next.MatchesPreviousDesktopSlot(a, [32]byte{}) {
		t.Fatal("ignored a changed setting or missing approval")
	}
	if err := os.Remove(a); err != nil {
		t.Fatal(err)
	}
	if !next.MatchesPreviousDesktopSlot(a, before) {
		t.Fatal("migration attempted to use the previous executable")
	}
	intact = false
	if next.MatchesPreviousDesktopSlot(a, before) {
		t.Fatal("accepted an unverified current adapter")
	}
	intact = true
	t.Setenv("DATABUDDY_SERVER", "java-api")
	if next.MatchesPreviousDesktopSlot(a, before) {
		t.Fatal("accepted migration outside the employee desktop")
	}
}

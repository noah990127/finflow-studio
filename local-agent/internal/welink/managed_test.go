package welink

import (
	"os"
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

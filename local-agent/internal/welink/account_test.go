package welink

import (
	"os"
	"testing"
)

func TestManagedAccountStateAndLogin(t *testing.T) {
	for _, state := range []string{"LOGIN_REQUIRED", "CLI_MISSING"} {
		raw := []byte(`{"state":"` + state + `","protocol":"welink-cli/v1"}`)
		if AccountState(accountIssue(raw)) != state {
			t.Fatal(state)
		}
	}
	for _, raw := range []string{`{"state":"LOGIN_REQUIRED","protocol":"welink-cli/v1","url":"bad"}`, `{"state":"CLI_MISSING","state":"LOGIN_REQUIRED","protocol":"welink-cli/v1"}`, `{"state":"LOGIN_REQUIRED"}`} {
		if accountIssue([]byte(raw)) != nil {
			t.Fatal("invalid login hint accepted")
		}
	}
	if AccountState(identityMismatch) != "MISMATCH" || AccountState(failed) != "UNAVAILABLE" || AccountState(nil) != "READY" {
		t.Fatal("ambiguous status")
	}
	path, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	if err = InteractiveLogin(t.Context(), path, func() bool { return true }); err != nil {
		t.Fatal(err)
	}
	if err = InteractiveLogin(t.Context(), path, func() bool { return false }); err != failed {
		t.Fatal("integrity")
	}
	t.Setenv("DATABUDDY_SERVER", "java-api")
	if err = InteractiveLogin(t.Context(), path, func() bool { return true }); err != ErrDesktop {
		t.Fatal("server")
	}
}

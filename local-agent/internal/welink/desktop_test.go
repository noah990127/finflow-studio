package welink

import (
	"errors"
	"testing"
)

func TestServiceCannotInvokeEvenAfterLoading(t *testing.T) {
	for _, name := range []string{"DATABUDDY_SERVER", "KUBERNETES_SERVICE_HOST", "container", "SSH_CONNECTION", "SSH_TTY"} {
		t.Run(name, func(t *testing.T) {
			t.Setenv(name, "false")
			for _, op := range []string{"IDENTITY", "LIST", "IMPORT", "SEND"} {
				if _, err := new(Connector).run(t.Context(), request{Op: op}); !errors.Is(err, ErrDesktop) {
					t.Fatal(op, err)
				}
			}
		})
	}
}

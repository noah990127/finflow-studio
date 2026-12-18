package welink

import "testing"

func TestHeadlessOrForwardedDisplayDenied(t *testing.T) {
	t.Setenv("WAYLAND_DISPLAY", "")
	for _, d := range []string{"", "localhost:0", "other-host:1", ":65535", "../../etc/passwd"} {
		t.Setenv("DISPLAY", d)
		if interactiveDesktop() {
			t.Fatalf("accepted %q", d)
		}
	}
}

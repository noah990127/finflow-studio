package welink

import "os"

// Applied to every native call, including IDENTITY, automatic imports and SEND.
// No positive "allow server" switch. A server marker always wins over a display.
var ErrDesktop = &Error{Code: "NOT_ALLOWED", Message: "WeLink CLI 仅允许在员工本人已登录的图形桌面运行，禁止在服务端、容器或后台系统服务中使用"}

// CheckDesktop applies the same session boundary to the bundled browser.
func CheckDesktop() error { return requireDesktop() }

func requireDesktop() error {
	for _, key := range []string{"DATABUDDY_SERVER", "KUBERNETES_SERVICE_HOST", "container", "SSH_CONNECTION", "SSH_TTY"} {
		if _, set := os.LookupEnv(key); set {
			return ErrDesktop
		}
	}
	if !interactiveDesktop() {
		return ErrDesktop
	}
	return nil
}

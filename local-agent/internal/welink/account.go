package welink

import (
	"context"
	"time"
)

// A failed exit, malformed reply or timeout never implies a missing installation
// or an instruction to sign in. Only the pinned adapter may report those states.
var (
	ErrMissing = &Error{Code: "CLI_MISSING", Message: "未找到受信任的 WeLink CLI，请从公司软件中心安装后重新检测"}
	ErrSignIn  = &Error{Code: "LOGIN_REQUIRED", Message: "请在本机扫码登录 WeLink CLI 后重新检测"}
)

func accountIssue(raw []byte) error {
	var reply struct {
		Protocol string `json:"protocol"`
		State    string `json:"state"`
	}
	if decode(raw, &reply) && reply.Protocol == ProtocolV1 {
		switch reply.State {
		case "CLI_MISSING":
			return ErrMissing
		case "LOGIN_REQUIRED":
			return ErrSignIn
		}
	}
	return nil
}

func AccountState(err error) string {
	switch err {
	case nil:
		return "READY"
	case identityMismatch:
		return "MISMATCH"
	case ErrMissing:
		return "CLI_MISSING"
	case ErrSignIn:
		return "LOGIN_REQUIRED"
	default:
		return "UNAVAILABLE"
	}
}

// InteractiveLogin is never in the grant, device queue or HTTP handler.
// Only the local adapter can display the real QR and retain the resulting
// credentials. The caller must perform a new, independent IDENTITY check.
func InteractiveLogin(ctx context.Context, path string, verify func() bool) error {
	if err := requireDesktop(); err != nil {
		return err
	}
	if verify == nil || !verify() {
		return failed
	}
	info, ok := executable(path)
	if !ok {
		return failed
	}
	protocol := ProtocolV1
	c := &Connector{cfg: config{Protocol: &protocol, Executable: path, Commands: map[string][]string{"LOGIN": {"login"}}}, executableInfo: info, verifyFiles: verify}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Minute)
	defer cancel()
	raw, err := c.run(ctx, request{JobID: probeID(), Op: "LOGIN"})
	if err != nil {
		return err
	}
	if len(raw) != 0 {
		return invalid
	}
	return nil
}

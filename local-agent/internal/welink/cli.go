package welink

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

// The owner must install a trusted native program. These checks catch common
// configuration mistakes. An arbitrary user-provided executable is not sandboxed.
func executable(path string) (os.FileInfo, bool) {
	if !filepath.IsAbs(path) || path != filepath.Clean(path) {
		return nil, false
	}
	base := strings.TrimSuffix(strings.ToLower(filepath.Base(path)), ".exe")
	switch base {
	case "cmd", "powershell", "pwsh", "wscript", "cscript", "sh", "bash", "dash", "fish", "zsh", "ksh", "csh", "tcsh", "busybox", "env", "osascript", "python", "python3", "node", "perl", "ruby":
		return nil, false
	}
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || writableByOthers(info) {
		return nil, false
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, false
	}
	defer f.Close()
	var header [4]byte
	if _, err := io.ReadFull(f, header[:]); err != nil {
		return nil, false
	}
	if runtime.GOOS == "windows" {
		return info, strings.EqualFold(filepath.Ext(path), ".exe") && string(header[:2]) == "MZ"
	}
	if info.Mode().Perm()&0111 == 0 {
		return nil, false
	}
	switch string(header[:]) {
	case "\x7fELF", "\xce\xfa\xed\xfe", "\xcf\xfa\xed\xfe", "\xfe\xed\xfa\xce", "\xfe\xed\xfa\xcf", "\xca\xfe\xba\xbe", "\xca\xfe\xba\xbf":
		return info, true
	}
	return nil, false
}

// Only let the adapter locate the user's login store. In particular, do not
// inherit tokens, proxy credentials, loader variables or the agent's PATH.
func loginEnvironment() []string {
	env := []string{"LANG=C.UTF-8"}
	for _, key := range []string{"HOME", "XDG_CONFIG_HOME", "XDG_RUNTIME_DIR", "USERPROFILE", "LOCALAPPDATA", "APPDATA", "SystemRoot", "TMPDIR", "TEMP", "TMP"} {
		if value := os.Getenv(key); value != "" {
			env = append(env, key+"="+value)
		}
	}
	return env
}

type output struct {
	data     bytes.Buffer
	cancel   context.CancelFunc
	overflow bool
}

func (o *output) Write(p []byte) (int, error) {
	if o.data.Len()+len(p) > maxJSON {
		o.overflow = true
		o.cancel()
		return 0, io.ErrShortWrite
	}
	return o.data.Write(p)
}

// VerifyPairing probes only the adapter selected by this workstation. Neither
// the pairing code nor the device secret is ever a CLI input. Export-only
// installations have no adapter; an export + SEND installation still has one.
func (c *Connector) VerifyPairing(ctx context.Context) error {
	if c.executableInfo == nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, time.Duration(c.cfg.TimeoutSeconds)*time.Second)
	defer cancel()
	return c.verifyIdentity(ctx, probeID(), "")
}

func probeID() string {
	var id [16]byte
	rand.Read(id[:])
	id[6] = id[6]&0x0f | 0x40
	id[8] = id[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", id[:4], id[4:6], id[6:8], id[8:10], id[10:])
}

// CheckMeetingList uses the production LIST protocol, including validation of
// the requested date and the IDENTITY probe. Never return meeting data here.
func (c *Connector) CheckMeetingList(ctx context.Context, date string) (int, error) {
	if c.MeetingSource() != "CLI" {
		return 0, denied
	}
	payload, err := json.Marshal(map[string]string{"date": date})
	if err != nil {
		return 0, badInput
	}
	raw, err := c.Execute(ctx, probeID(), "LIST", payload)
	if err != nil {
		return 0, err
	}
	var list listing
	if !decode(raw, &list) || list.Meetings == nil {
		return 0, invalid
	}
	return len(list.Meetings), nil
}

func (c *Connector) verifyIdentity(ctx context.Context, jobID, op string) error {
	// Do not supply an expected value to the probe. Check the active identity
	// independently, then require the adapter to bind the operation to that
	// same account and attest it again in the result.
	raw, err := c.run(ctx, request{JobID: jobID, Op: "IDENTITY"})
	if err != nil {
		return err
	}
	if c.verifyFiles != nil {
		if issue := accountIssue(raw); issue != nil {
			return issue
		}
	}
	return c.checkIdentityFor(raw, op)
}

func (c *Connector) authorizedCall(ctx context.Context, r *request) ([]byte, error) {
	if err := c.verifyIdentity(ctx, r.JobID, r.Op); err != nil {
		return nil, err
	}
	r.ExpectedAccount = c.cfg.ExpectedAccount
	return c.run(ctx, *r)
}

func (c *Connector) invoke(ctx context.Context, r request) (json.RawMessage, error) {
	raw, err := c.authorizedCall(ctx, &r)
	if err != nil {
		return nil, err
	}
	return result(r, raw)
}

func (c *Connector) run(ctx context.Context, r request) ([]byte, error) {
	if err := requireDesktop(); err != nil {
		return nil, err
	}
	if c.verifyFiles != nil && !c.verifyFiles() {
		return nil, failed
	}
	args := c.cfg.Commands[r.Op]
	if r.Op == "MINUTES" && c.verifyFiles != nil && c.supportsMinutes() {
		// Keep the signed managed profile and existing pairing digest stable.
		args = []string{"minutes"}
	}
	if len(args) == 0 {
		return nil, denied
	}
	info, ok := executable(c.cfg.Executable)
	if !ok || !os.SameFile(c.executableInfo, info) || info.Size() != c.executableInfo.Size() || !info.ModTime().Equal(c.executableInfo.ModTime()) {
		return nil, failed
	}
	r.Protocol = c.Protocol()
	body, err := json.Marshal(r)
	if err != nil {
		return nil, badInput
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	out := &output{cancel: cancel}
	cmd := exec.CommandContext(ctx, c.cfg.Executable, args...)
	configureConsole(cmd)
	cmd.Env = loginEnvironment()
	cmd.Dir = filepath.Dir(c.cfg.Executable)
	cmd.Stdin = bytes.NewReader(append(body, '\n'))
	cmd.Stdout = out
	// A nil Stderr goes to the null device. Bound pipe waits even if the CLI
	// unexpectedly leaves a child process holding its output open.
	cmd.WaitDelay = 2 * time.Second
	if err := cmd.Start(); err != nil {
		return nil, failed
	}
	if err := cmd.Wait(); err != nil || ctx.Err() != nil || out.overflow {
		if r.Op == "SEND" {
			return nil, uncertain
		}
		if out.overflow {
			return nil, invalid
		}
		if ctx.Err() != nil {
			return nil, timedOut
		}
		return nil, failed
	}
	return out.data.Bytes(), nil
}

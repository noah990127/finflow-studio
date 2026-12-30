package welink

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"os"
	"path/filepath"
	"time"
)

// Managed is for a release-pinned adapter on the employee's desktop only.
// The private adapter normalizes the logged-in identity to the Studio actor.
// No endpoint or job can select a program, argv, recipient ID or local account.
func Managed(ctx context.Context, path string, aliases []string, account string, verify func() bool) (*Connector, error) {
	if err := requireDesktop(); err != nil {
		return nil, err
	}
	if verify == nil || !verify() {
		return nil, failed
	}
	protocol := ProtocolV1
	cfg := config{Protocol: &protocol, Executable: path, ExpectedAccount: account, TimeoutSeconds: 25,
		Commands: map[string][]string{"IDENTITY": {"identity"}, "LIST": {"list"}, "IMPORT": {"import"}}}
	if len(aliases) > 0 {
		cfg.Commands["SEND"] = []string{"send"}
		cfg.Targets = make(map[string]string)
		for _, alias := range aliases {
			if _, exists := cfg.Targets[alias]; exists {
				return nil, denied
			}
			cfg.Targets[alias] = alias
		}
	}
	c := &Connector{cfg: cfg, verifyFiles: verify}
	if account == "" {
		info, ok := executable(path)
		if !ok {
			return nil, failed
		}
		c.executableInfo = info
		probe, cancel := context.WithTimeout(ctx, 25*time.Second)
		defer cancel()
		raw, err := c.run(probe, request{JobID: probeID(), Op: "IDENTITY"})
		if err != nil {
			return nil, err
		}
		if issue := accountIssue(raw); issue != nil {
			return nil, issue
		}
		var response identity
		if json.Unmarshal(raw, &response) != nil || response.Account == "" {
			return nil, ErrProtocol
		}
		c.cfg.ExpectedAccount = response.Account
		if err := c.checkIdentity(raw); err != nil {
			return nil, err
		}
	}
	if err := c.validate(); err != nil {
		return nil, err
	}
	// Keep the absolute path and the entire grant in every digest.
	approved, err := managedDigest(c.cfg)
	if err != nil {
		return nil, failed
	}
	c.digest = approved
	return c, nil
}

func managedDigest(cfg config) ([32]byte, error) {
	raw, err := json.Marshal(cfg)
	if err != nil {
		return [32]byte{}, err
	}
	return sha256.Sum256(raw), nil
}

// MatchesPreviousDesktopSlot is only for a confirmed installer transaction.
// Reconstruct the prior grant without reading or running the old executable.
// A regular connector load must still match the active path's exact digest.
func (c *Connector) MatchesPreviousDesktopSlot(previous string, approved [32]byte) bool {
	if c == nil || c.verifyFiles == nil || c.executableInfo == nil || approved == ([32]byte{}) ||
		c.Protocol() != ProtocolV1 || c.cfg.ExpectedAccount == "" || requireDesktop() != nil {
		return false
	}
	cfg := c.cfg
	dir := filepath.Dir(cfg.Executable)
	slot := filepath.Dir(dir)
	root := filepath.Dir(slot)
	if !filepath.IsAbs(cfg.Executable) || filepath.Base(root) != "Desktop" {
		return false
	}
	a := filepath.Join(root, "app", "enterprise", "adapter.exe")
	b := filepath.Join(root, "app-b", "enterprise", "adapter.exe")
	if !(cfg.Executable == a && previous == b || cfg.Executable == b && previous == a) {
		return false
	}
	for _, path := range []string{root, slot, dir} {
		if info, err := os.Lstat(path); err != nil || !info.IsDir() {
			return false
		}
	}
	if info, ok := executable(cfg.Executable); !ok || !os.SameFile(c.executableInfo, info) || !c.verifyFiles() {
		return false
	}
	if current, err := managedDigest(cfg); err != nil || current != c.digest {
		return false
	}
	cfg.Executable = previous
	digest, err := managedDigest(cfg)
	return err == nil && digest == approved
}

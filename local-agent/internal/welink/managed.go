package welink

import (
	"context"
	"crypto/sha256"
	"encoding/json"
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
	// A signed binary upgrade keeps the same grant. A changed actor,
	// executable location, protocol or target set requires fresh approval.
	approved, err := json.Marshal(c.cfg)
	if err != nil {
		return nil, failed
	}
	c.digest = sha256.Sum256(approved)
	return c, nil
}

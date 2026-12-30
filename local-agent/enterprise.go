package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"

	"databuddy/local-agent/internal/welink"
)

// Empty in generic packages. Pinned in BOTH the console and login helper.
// Only the installer knows where the managed desktop payload is located.
var enterpriseDigest string
var errEnterprise = errors.New("企业组件未通过完整性或账号检查，请联系管理员核对发行版本和本机登录账号")

type enterprisePolicy struct {
	Protocol string            `json:"protocol"`
	Aliases  []string          `json:"aliases"`
	Files    map[string]string `json:"files"`
	dir      string
}

func enterpriseAt(dir, digest string) (*enterprisePolicy, error) {
	if !private(dir, true) {
		return nil, errEnterprise
	}
	raw, err := readLimited(filepath.Join(dir, "policy.json"), 64<<10)
	hash := sha256.Sum256(raw)
	var p enterprisePolicy
	if err != nil || hex.EncodeToString(hash[:]) != digest || json.Unmarshal(raw, &p) != nil ||
		p.Protocol != welink.ProtocolV1 || p.Files["adapter.exe"] == "" {
		return nil, errEnterprise
	}
	for name := range p.Files {
		if name != "adapter.exe" && name != "welink.exe" && name != "root.pem" {
			return nil, errEnterprise
		}
	}
	p.dir = dir
	if !p.intact() {
		return nil, errEnterprise
	}
	return &p, nil
}

func (p *enterprisePolicy) intact() bool {
	entries, err := os.ReadDir(p.dir)
	if err != nil || len(entries) != len(p.Files)+1 {
		return false
	}
	for name, hash := range p.Files {
		if !matchesFile(filepath.Join(p.dir, name), hash) {
			return false
		}
	}
	return true
}

func enterprise() (*enterprisePolicy, error) {
	exe, err := loginDestination(store{})
	if err != nil || enterpriseDigest == "" || studioOrigin == "" || embeddedManifest == "" {
		return nil, errEnterprise
	}
	app, err := activeApp(filepath.Join(filepath.Dir(exe), "..", "Desktop"))
	if err != nil {
		return nil, errEnterprise
	}
	return enterpriseAt(filepath.Join(app, "enterprise"), enterpriseDigest)
}

func (p *enterprisePolicy) ca() ([]byte, error) {
	if p.Files["root.pem"] == "" {
		return nil, nil
	}
	data, err := readLimited(filepath.Join(p.dir, "root.pem"), 1<<20)
	hash := sha256.Sum256(data)
	if err != nil || hex.EncodeToString(hash[:]) != p.Files["root.pem"] {
		return nil, errCA
	}
	return data, nil
}

func (p *enterprisePolicy) connector(ctx context.Context, account string) (*welink.Connector, error) {
	return welink.Managed(ctx, filepath.Join(p.dir, "adapter.exe"), p.Aliases, account, p.intact)
}

func (d *device) connector() (*welink.Connector, error) {
	if !d.Enterprise {
		return welink.Load(d.ConfigPath)
	}
	p, err := enterprise()
	if err != nil || d.Actor == "" || d.Server != studioOrigin || d.ConfigPath != filepath.Join(p.dir, "policy.json") {
		return nil, errEnterprise
	}
	return p.connector(context.Background(), d.Actor)
}

func managedOptions(ctx context.Context, s store) (pairOptions, error) {
	p, err := enterprise()
	if err != nil {
		return pairOptions{}, err
	}
	c, err := p.connectWithLogin(ctx, s, "")
	if err != nil {
		return pairOptions{}, err
	}
	showSettings(s, c)
	digest := c.ConfigDigest()
	return pairOptions{config: filepath.Join(p.dir, "policy.json"), managed: c, interactive: true, previewDigest: &digest}, nil
}

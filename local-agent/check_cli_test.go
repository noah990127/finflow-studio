package main

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func writeCLI(t *testing.T, path, account string, commands map[string][]string, extra map[string]any) {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	config := map[string]any{"executable": exe, "expectedAccount": account, "commands": commands}
	for key, value := range extra {
		config[key] = value
	}
	raw, err := json.Marshal(config)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, raw, 0600); err != nil {
		t.Fatal(err)
	}
}

func TestCheckCLIPrivateOutput(t *testing.T) {
	path := filepath.Join(t.TempDir(), "sensitive config.json")
	writeCLI(t, path, "local:alice", map[string][]string{
		"IDENTITY": {"probe-pairing"}, "LIST": {"probe-list"}, "IMPORT": {"probe-list"},
	}, nil)
	for _, tc := range []struct{ date, suffix string }{
		{"", ""}, {"2026-01-03", "，会议列表校验通过，共 1 场"}, {"2026-01-04", "，会议列表校验通过，共 0 场"},
	} {
		args := []string{"--config", path}
		if tc.date != "" {
			args = append(args, "--date", tc.date)
		}
		var out bytes.Buffer
		if err := checkCLI(t.Context(), args, &out); err != nil {
			t.Fatal(err)
		}
		if out.String() != "本机 WeLink CLI 身份核验通过"+tc.suffix+"\n" {
			t.Fatal("self-check must only return status and optional count")
		}
	}
	for _, args := range [][]string{
		{"--config", path, "--date", "2026-01-05"},
		{"--config", path, "--date", "2026-01-06"},
		{"--config", path, "--date", "2026-02-30"},
		{"--config", path, "--date="},
		{"--config", path, "--config", path},
		{"--config", path, "--server", "https://private"},
		{"--config", path, "--state-dir", "sensitive"},
		{"--config", path, "SEND"}, {"--config", "sensitive"},
	} {
		var out bytes.Buffer
		err := checkCLI(t.Context(), args, &out)
		if err == nil || out.Len() != 0 || strings.ContainsAny(err.Error(), "/\\") ||
			strings.Contains(err.Error(), "private") || strings.Contains(err.Error(), "local:") || strings.Contains(err.Error(), "sensitive") {
			t.Fatal("invalid input or adapter result accepted, or sensitive data printed")
		}
	}
}

func TestCheckCLIProfileIsReadOnly(t *testing.T) {
	home := t.TempDir()
	for _, key := range []string{"HOME", "XDG_CONFIG_HOME", "AppData"} {
		t.Setenv(key, home)
	}
	s, err := defaultStore()
	if err != nil || !strings.HasPrefix(s.dir, home+string(os.PathSeparator)) {
		t.Fatal("could not isolate user profile")
	}
	commands := map[string][]string{
		"IDENTITY": {"probe-pairing"}, "LIST": {"probe-list"}, "IMPORT": {"probe-list"},
	}
	t.Chdir(t.TempDir())
	writeCLI(t, "welink-cli.json", "local:alice", commands, nil)
	if err := command(t.Context(), []string{"check-cli"}); err == nil {
		t.Fatal("working directory must not supply the default config")
	}
	if _, err := os.Lstat(s.dir); !os.IsNotExist(err) {
		t.Fatal("missing profile must not be created")
	}
	if err := os.MkdirAll(s.dir, 0700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(s.dir, "welink-cli.json")
	writeCLI(t, path, "local:bob", commands, nil)
	if err := command(t.Context(), []string{"check-cli"}); err == nil || strings.Contains(err.Error(), "local:") {
		t.Fatal("wrong local identity accepted or exposed")
	}
	writeCLI(t, path, "local:alice", commands, nil)
	if err := command(t.Context(), []string{"check-cli"}); err != nil {
		t.Fatal(err)
	}
	if contents, err := os.ReadDir(s.dir); err != nil || len(contents) != 1 || contents[0].Name() != "welink-cli.json" {
		t.Fatal("self-check must not pair or create files")
	}
}

func TestCheckCLIRefusesFolderWithSender(t *testing.T) {
	path := filepath.Join(t.TempDir(), "mixed.json")
	writeCLI(t, path, "local:alice", map[string][]string{"IDENTITY": {"probe-pairing"}, "SEND": {"probe-list"}},
		map[string]any{"exportDir": t.TempDir(), "targets": map[string]string{"alias": "private"}})
	for _, args := range [][]string{{"--config", path}, {"--config", path, "--date", "2026-01-03"}} {
		var out bytes.Buffer
		err := checkCLI(t.Context(), args, &out)
		if err == nil || !strings.Contains(err.Error(), "转写文件夹") || out.Len() != 0 {
			t.Fatal("folder with CLI sender must not pass a CLI meeting check")
		}
	}
}

func TestStrictPreflightRequiresAnExplicitLocalContract(t *testing.T) {
	path := filepath.Join(t.TempDir(), "cli.json")
	args := []string{"--config", path, "--require-protocol", "welink-cli/v1", "--date", "2026-01-03"}
	var out bytes.Buffer
	writeCLI(t, path, "local:alice", map[string][]string{
		"IDENTITY": {"probe-pairing"}, "LIST": {"probe-list"}, "IMPORT": {"unused"},
	}, nil)
	if err := checkCLI(t.Context(), args, &out); err == nil || out.Len() > 0 {
		t.Fatal("accepted legacy configuration")
	}
	writeCLI(t, path, "local:alice", map[string][]string{
		"IDENTITY": {"probe-v1"}, "LIST": {"probe-v1"}, "IMPORT": {"probe-v1"},
	}, map[string]any{"protocol": "welink-cli/v1"})
	for _, bad := range [][]string{
		{"--config", path, "--require-protocol=welink-cli/v2"},
		{"--config", path, "--require-protocol="},
		append(args, "--require-protocol=welink-cli/v1"),
	} {
		if err := checkCLI(t.Context(), bad, &out); err == nil || out.Len() > 0 {
			t.Fatal("bad protocol requirement accepted")
		}
	}
	before, _ := os.ReadFile(path)
	if err := checkCLI(t.Context(), args, &out); err != nil || out.String() != "本机 WeLink CLI 身份核验通过，会议列表校验通过，共 0 场，协议 welink-cli/v1\n" {
		t.Fatal("versioned identity and list did not pass", err)
	}
	if after, err := os.ReadFile(path); err != nil || !bytes.Equal(before, after) {
		t.Fatal("preflight changed the device configuration")
	}
}

func TestEnterpriseUpgradeChecksOriginalGrant(t *testing.T) {
	home := t.TempDir()
	for _, key := range []string{"HOME", "XDG_CONFIG_HOME", "AppData"} {
		t.Setenv(key, home)
	}
	s, err := defaultStore()
	if err != nil || os.MkdirAll(s.dir, 0700) != nil {
		t.Fatal("cannot isolate device")
	}
	path := filepath.Join(s.dir, "welink-cli.json")
	commands := map[string][]string{"IDENTITY": {"probe-pairing"}, "LIST": {"probe-list"}, "IMPORT": {"probe-list"}}
	writeCLI(t, path, "local:alice", commands, nil)
	d := &device{ID: "c61562aa-e345-4c16-8ef7-1a489e7bd2ab", Actor: "alice", TenantName: "private", ConfigPath: path, Secret: strings.Repeat("A", 43)}
	c, err := d.connector()
	if err != nil {
		t.Fatal(err)
	}
	d.ConfigDigest = c.ConfigDigest()
	if err := s.save(d); err != nil {
		t.Fatal(err)
	}
	original := enterpriseDigest
	defer func() { enterpriseDigest = original }()
	enterpriseDigest = "enterprise-upgrade"
	var out bytes.Buffer
	if err := checkCLI(t.Context(), nil, &out); err != nil {
		t.Fatal(err)
	}
	writeCLI(t, path, "local:bob", commands, nil)
	if err := checkCLI(t.Context(), nil, &out); err != errChanged {
		t.Fatal("changed account accepted")
	}
}

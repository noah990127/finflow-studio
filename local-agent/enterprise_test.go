package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"testing"
)

func TestEnterprisePayloadRejectsSubstitutionAndExtraFiles(t *testing.T) {
	dir := t.TempDir()
	write := func(name, body string) string {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(body), 0600); err != nil {
			t.Fatal(err)
		}
		return fmt.Sprintf("%x", sha256.Sum256([]byte(body)))
	}
	files := map[string]string{"adapter.exe": write("adapter.exe", "adapter"), "root.pem": write("root.pem", "ca")}
	data, _ := json.Marshal(enterprisePolicy{Protocol: "welink-cli/v1", Files: files})
	digest := write("policy.json", string(data))
	p, err := enterpriseAt(dir, digest)
	if err != nil {
		t.Fatal(err)
	}
	if ca, err := p.ca(); err != nil || string(ca) != "ca" {
		t.Fatal("CA unavailable")
	}
	if _, err := enterpriseAt(dir, "bad"); err == nil {
		t.Fatal("invalid pin accepted")
	}
	write("adapter.exe", "changed")
	if p.intact() {
		t.Fatal("replaced adapter accepted")
	}
	write("adapter.exe", "adapter")
	write("root.pem", "changed")
	if _, err := p.ca(); err == nil {
		t.Fatal("changed CA accepted")
	}
	write("root.pem", "ca")
	write("welink.exe", "unexpected")
	if _, err := enterpriseAt(dir, digest); err == nil {
		t.Fatal("extra executable accepted")
	}
}

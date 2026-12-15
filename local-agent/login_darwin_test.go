package main

import (
	"encoding/xml"
	"os"
	"path/filepath"
	"slices"
	"testing"
)

func TestDarwinLaunchAgent(t *testing.T) {
	exe, f := temporaryLogin(t)
	if f.path != filepath.Join(os.Getenv("HOME"), "Library", "LaunchAgents", "com.databuddy.local-agent.plist") {
		t.Fatal("wrong LaunchAgent location", f.path)
	}
	var plist struct {
		Keys      []string  `xml:"dict>key"`
		Label     string    `xml:"dict>string"`
		Args      []string  `xml:"dict>array>string"`
		RunAtLoad *struct{} `xml:"dict>true"`
	}
	if err := xml.Unmarshal([]byte(f.content), &plist); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(plist.Keys, []string{"Label", "ProgramArguments", "RunAtLoad"}) ||
		plist.Label != "com.databuddy.local-agent" || plist.RunAtLoad == nil ||
		!slices.Equal(plist.Args, []string{exe, "background"}) {
		t.Fatal("unexpected launch settings", f.content)
	}
}

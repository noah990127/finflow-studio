package main

import (
	"encoding/binary"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"unicode/utf16"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

// Use an in-memory key. Tests must never change the user's actual login items.
type testStartupKey struct {
	name, value string
	kind        uint32
	writes      int
}

func (k *testStartupKey) GetValue(name string, buf []byte) (int, uint32, error) {
	if name != k.name {
		return 0, 0, registry.ErrNotExist
	}
	data := utf16.Encode([]rune(k.value + "\x00"))
	if n := len(data) * 2; n > len(buf) {
		return n, k.kind, registry.ErrShortBuffer
	}
	n, err := binary.Encode(buf, binary.LittleEndian, data)
	return n, k.kind, err
}

func (k *testStartupKey) SetStringValue(name, value string) error {
	k.name, k.value, k.kind = name, value, registry.SZ
	k.writes++
	return nil
}

func (k *testStartupKey) DeleteValue(name string) error {
	if name != k.name {
		return registry.ErrNotExist
	}
	k.name, k.value, k.kind = "", "", 0
	k.writes++
	return nil
}

func TestWindowsLoginCommand(t *testing.T) {
	base, err := windows.KnownFolderPath(windows.FOLDERID_LocalAppData, 0)
	if err != nil {
		t.Fatal(err)
	}
	exe, err := loginDestination(store{dir: t.TempDir()})
	if err != nil || exe != filepath.Join(base, "Databuddy", "Assistant", "Databuddy-Assistant.exe") {
		t.Fatal("unexpected login destination", err)
	}
	if cmd, err := loginCommand(exe); err != nil || cmd != `"`+exe+`" background` {
		t.Fatal("unexpected login command", err)
	}
	for _, bad := range []string{helperName, filepath.Join(t.TempDir(), helperName), exe + `" more`, exe + "\x00"} {
		if _, err := loginCommand(bad); err == nil {
			t.Fatal("accepted a different executable or additional arguments")
		}
	}
}

func TestWindowsStartupRegistration(t *testing.T) {
	const command = `"C:\Users\个人 & test\Databuddy-Assistant.exe" background`
	key := &testStartupKey{}
	for _, enable := range []bool{false, true, true, false, false} {
		if err := changeStartupEntry(key, command, enable); err != nil {
			t.Fatal(err)
		}
		if on, err := startupRegistered(key, command); err != nil || on != enable {
			t.Fatal("unexpected registration state", err)
		}
		if enable && (key.name != "Databuddy Assistant" || key.value != command || key.kind != registry.SZ) {
			t.Fatal("incorrect startup entry")
		}
	}
	if key.writes != 2 {
		t.Fatal("repeated settings changes must not re-create a startup entry")
	}
	for _, foreign := range []testStartupKey{
		{name: startupName, kind: registry.SZ, value: command + " other"},
		{name: startupName, kind: registry.SZ, value: command + "\x00other"},
		{name: startupName, kind: registry.SZ, value: strings.ToUpper(command)},
		{name: startupName, kind: registry.EXPAND_SZ, value: command},
	} {
		for _, enable := range []bool{true, false} {
			if err := changeStartupEntry(&foreign, command, enable); err == nil || foreign.writes != 0 {
				t.Fatal("must preserve a different startup item with the same name")
			}
		}
	}
}

func TestWindowsPackageDigest(t *testing.T) {
	original := helperSHA256
	t.Cleanup(func() { helperSHA256 = original })
	helperSHA256 = ""
	if verifyLoginDigest("") {
		t.Fatal("an unpinned build must not install a background executable")
	}
	source := filepath.Join(t.TempDir(), helperName)
	dest := filepath.Join(t.TempDir(), "Assistant", helperName)
	if err := os.WriteFile(source, []byte("test helper"), 0600); err != nil {
		t.Fatal(err)
	}
	digest, err := fileDigest(source)
	if err != nil {
		t.Fatal(err)
	}
	helperSHA256 = strings.Repeat("0", 64)
	if _, err := installCopy(source, dest, ""); err == nil {
		t.Fatal("installed a different helper")
	}
	helperSHA256 = digest
	if got, err := installCopy(source, dest, ""); err != nil || got != digest {
		t.Fatal("matching helper should install", err)
	}
}

func TestWindowsHelperRelease(t *testing.T) {
	path := filepath.Join(t.TempDir(), helperName)
	if err := os.WriteFile(path, []byte("previous"), 0600); err != nil {
		t.Fatal(err)
	}
	calls := 0
	err := changeHelperFile(path, func() error {
		calls++
		switch calls {
		case 1:
			return &os.PathError{Op: "remove", Path: path, Err: windows.ERROR_ACCESS_DENIED}
		case 2:
			return windows.ERROR_SHARING_VIOLATION
		default:
			return windows.ERROR_DISK_FULL
		}
	})
	if !errors.Is(err, windows.ERROR_DISK_FULL) || calls != 3 {
		t.Fatal("only brief Windows executable locks should be retried", calls, err)
	}
	calls = 0
	err = changeHelperFile(path, func() error {
		calls++
		if err := os.WriteFile(path, []byte("another file"), 0600); err != nil {
			t.Fatal(err)
		}
		return windows.ERROR_SHARING_VIOLATION
	})
	if !errors.Is(err, errInstallation) || calls != 1 {
		t.Fatal("a changed file must not be retried", calls, err)
	}
}

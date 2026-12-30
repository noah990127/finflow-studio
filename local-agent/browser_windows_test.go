package main

import (
	"fmt"
	"io"
	"os"
	"os/exec"
	"testing"
	"time"

	"golang.org/x/sys/windows"
)

// Exercise the real kernel process tree with just this test binary. The
// intermediary cannot spawn its leaf until the supervisor writes the byte.
func TestBrowserTreeFixture(t *testing.T) {
	switch os.Getenv("DATABUDDY_BROWSER_TEST_ROLE") {
	case "leaf":
		time.Sleep(30 * time.Second)
	case "runtime":
		var signal [1]byte
		if _, err := io.ReadFull(os.Stdin, signal[:]); err != nil {
			return
		}
		leaf := browserFixture(t, "leaf")
		if err := leaf.Start(); err != nil {
			t.Fatal(err)
		}
		fmt.Fprintln(os.Stdout, leaf.Process.Pid)
		_ = leaf.Process.Release()
		// Exit voluntarily on EOF or crash when the parent stops Python.
		_, _ = io.ReadFull(os.Stdin, signal[:])
	}
}

func browserFixture(t *testing.T, role string) *exec.Cmd {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(exe, "-test.run=^TestBrowserTreeFixture$")
	cmd.Env = append(os.Environ(), "DATABUDDY_BROWSER_TEST_ROLE="+role)
	hideBrowserConsole(cmd)
	return cmd
}

func TestBrowserTreeIsolation(t *testing.T) {
	other := browserFixture(t, "leaf")
	if err := other.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = other.Process.Kill(); _ = other.Wait() }()
	for _, mode := range []string{"clean exit", "runtime killed"} {
		t.Run(mode, func(t *testing.T) {
			cmd := browserFixture(t, "runtime")
			in, err := cmd.StdinPipe()
			if err != nil {
				t.Fatal(err)
			}
			out, err := cmd.StdoutPipe()
			if err != nil {
				t.Fatal(err)
			}
			if err := cmd.Start(); err != nil {
				t.Fatal(err)
			}
			defer func() {
				if cmd.ProcessState == nil {
					_ = cmd.Process.Kill()
					_ = cmd.Wait()
				}
			}()
			// Reproduce a supervised enterprise launcher, then nest our own job.
			outer, err := ownBrowserProcess(cmd.Process)
			if err != nil {
				t.Fatal(err)
			}
			defer outer()
			release, err := ownBrowserProcess(cmd.Process)
			if err != nil {
				t.Fatal(err)
			}
			defer func() {
				if release != nil {
					release()
				}
			}()
			if _, err := in.Write([]byte{'S'}); err != nil {
				t.Fatal(err)
			}
			var pid uint32
			if _, err := fmt.Fscan(out, &pid); err != nil {
				t.Fatal(err)
			}
			leaf, err := windows.OpenProcess(windows.SYNCHRONIZE, false, pid)
			if err != nil {
				t.Fatal(err)
			}
			defer windows.CloseHandle(leaf)
			if mode == "runtime killed" {
				if err := cmd.Process.Kill(); err != nil {
					t.Fatal(err)
				}
			}
			_ = in.Close()
			if err := cmd.Wait(); err != nil && mode == "clean exit" {
				t.Fatal(err)
			}
			if state, err := windows.WaitForSingleObject(leaf, 0); err != nil || state != uint32(windows.WAIT_TIMEOUT) {
				t.Fatal("no live browser descendant before release", state, err)
			}
			release()
			release = nil
			if state, err := windows.WaitForSingleObject(leaf, 1500); err != nil || state != windows.WAIT_OBJECT_0 {
				t.Fatal("browser descendant survived", state, err)
			}
			if err := other.Process.WithHandle(func(h uintptr) {
				if state, err := windows.WaitForSingleObject(windows.Handle(h), 0); err != nil || state != uint32(windows.WAIT_TIMEOUT) {
					t.Error("unrelated process stopped", state, err)
				}
			}); err != nil {
				t.Fatal(err)
			}
		})
	}
}

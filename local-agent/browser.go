package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"databuddy/local-agent/internal/welink"
)

// Both the installer and the login helper pin the same zipapp. No executable,
// arguments, environment, or runtime directory can be supplied by the server.
var browserSHA256 string

// Set only in the offline Windows release, in both foreground and login EXEs.
var embeddedManifest string
var errBrowser = errors.New("请通过完整桌面助手安装包运行 Start.cmd 或 Start.sh，检查本机浏览器组件")

func (s store) browserRuntime() (string, string, error) {
	if embeddedManifest != "" {
		base, err := loginDestination(s)
		if err != nil {
			return "", "", errBrowser
		}
		app, err := activeApp(filepath.Join(filepath.Dir(base), "..", "Desktop"))
		if err != nil {
			return "", "", errBrowser
		}
		return embeddedRuntime(app)
	}
	dir := filepath.Join(s.dir, "browser", browserSHA256)
	archive := filepath.Join(dir, "runtime.pyz")
	config := filepath.Join(dir, "python.path")
	if len(browserSHA256) != 64 || !private(s.dir, true) || !private(filepath.Dir(dir), true) || !private(dir, true) || !private(config, false) || !private(archive, false) {
		return "", "", errBrowser
	}
	sum, err := fileDigest(archive)
	if err != nil || sum != browserSHA256 {
		return "", "", errBrowser
	}
	name, err := readLimited(config, 4096)
	path := string(name)
	if err != nil || !filepath.IsAbs(path) {
		return "", "", errBrowser
	}
	switch strings.ToLower(filepath.Base(path)) {
	case "python.exe", "python", "python3", "python3.12":
	default:
		return "", "", errBrowser
	}
	return path, archive, nil
}

func (d *device) browserKey() string {
	hash := sha256.Sum256([]byte("databuddy-browser-v1:" + d.Secret))
	return base64.RawURLEncoding.EncodeToString(hash[:])
}

// Never inherit arbitrary credentials, PYTHONPATH or service settings.
func browserEnv(runtimeDir string) []string {
	env := []string{}
	for _, key := range strings.Fields(`PATH HOME USER USERNAME LANG LC_ALL SYSTEMROOT WINDIR USERPROFILE
        APPDATA LOCALAPPDATA TEMP TMP TMPDIR XDG_CONFIG_HOME XDG_RUNTIME_DIR DISPLAY XAUTHORITY
        WAYLAND_DISPLAY DBUS_SESSION_BUS_ADDRESS SSL_CERT_FILE SSL_CERT_DIR
        BROWSER_MODEL_BASE_URL BROWSER_MODEL_NAME BROWSER_MODEL_API_KEY_FILE BROWSER_MODEL_API_KEY
        BROWSER_EXECUTABLE_PATH BROWSER_SITES_JSON PLAYWRIGHT_BROWSERS_PATH`) {
		if embeddedManifest != "" && (key == "BROWSER_EXECUTABLE_PATH" || key == "PLAYWRIGHT_BROWSERS_PATH") {
			continue
		}
		if value, ok := os.LookupEnv(key); ok {
			env = append(env, key+"="+value)
		}
	}
	if embeddedManifest != "" {
		env = append(env, "PLAYWRIGHT_BROWSERS_PATH=0",
			"BROWSER_EXECUTABLE_PATH="+filepath.Join(runtimeDir, "chromium", "chrome.exe"))
	}
	return env
}

type browserChild struct {
	cmd  *exec.Cmd
	pipe io.WriteCloser
	done chan struct{}
}

func (b *browserChild) stop() {
	if b.cmd == nil {
		return
	}
	b.pipe.Close()
	select {
	case <-b.done:
	case <-time.After(6 * time.Second):
		b.cmd.Process.Kill()
		<-b.done
	}
	*b = browserChild{}
}

func (b *browserChild) sync(w *worker, enabled bool) {
	if !enabled || welink.CheckDesktop() != nil {
		b.stop()
		return
	}
	if b.cmd != nil {
		select {
		case <-b.done:
			b.stop()
		default:
			return
		}
	}
	python, archive, err := w.s.browserRuntime()
	if err != nil {
		fmt.Fprintln(w.log, errBrowser)
		return
	}
	cmd := exec.Command(python, "-I", "-B", archive)
	hideBrowserConsole(cmd)
	cmd.Dir = filepath.Dir(archive)
	cmd.Env = browserEnv(cmd.Dir)
	pipe, err := cmd.StdinPipe()
	if err != nil {
		return
	}
	if cmd.Start() != nil {
		pipe.Close()
		fmt.Fprintln(w.log, errBrowser)
		return
	}
	// The managed zipapp waits for the first line on stdin before opening a
	// session. Bind its exact process handle before releasing that line.
	release, err := ownBrowserProcess(cmd.Process)
	if err != nil {
		pipe.Close()
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
		fmt.Fprintln(w.log, "无法隔离本机浏览器进程。请检查系统安全策略。")
		return
	}
	done := make(chan struct{})
	*b = browserChild{cmd, pipe, done}
	go func() {
		_ = cmd.Wait()
		release()
		close(done)
	}()
	if json.NewEncoder(pipe).Encode(map[string]string{
		"owner": w.d.Actor, "origin": w.d.Server, "secret": w.d.browserKey(), "ca": string(w.d.CA),
	}) != nil {
		b.stop()
	}
}

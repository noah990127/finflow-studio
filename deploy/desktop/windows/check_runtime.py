"""Installer smoke check. No user profile, network target, credentials or pair requests."""
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time


def supervised_probe():
    """Keep the self-test's process tree separate from NSIS and the employee's apps."""
    import ctypes as c
    from ctypes import wintypes as wt

    # JOBOBJECT_EXTENDED_LIMIT_INFORMATION, including its nested basic limits,
    # IO_COUNTERS and memory limits. Use native pointer alignment on x64.
    class ExtendedLimits(c.Structure):
        _fields_ = [
            ("process_time", c.c_int64), ("job_time", c.c_int64), ("flags", wt.DWORD),
            ("min_ws", c.c_size_t), ("max_ws", c.c_size_t), ("max_processes", wt.DWORD),
            ("affinity", c.c_size_t), ("priority", wt.DWORD), ("scheduling", wt.DWORD),
            ("io_counters", c.c_uint64 * 6), ("memory_limits", c.c_size_t * 4),
        ]

    class Accounting(c.Structure):
        _fields_ = [("times", c.c_int64 * 4), ("faults", wt.DWORD), ("total", wt.DWORD),
                    ("active", wt.DWORD), ("terminated", wt.DWORD)]

    kernel = c.WinDLL("kernel32")
    kernel.CreateJobObjectW.restype = wt.HANDLE
    job = wt.HANDLE(kernel.CreateJobObjectW(None, None))
    if not job:
        return 4
    try:
        limits = ExtendedLimits(flags=0x2000)  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if not kernel.SetInformationJobObject(job, 9, c.byref(limits), c.sizeof(limits)):
            return 4
        # Use the handle returned by CreateProcess, not an executable name or PID.
        # The child cannot start Playwright until the job owns it. On an installer
        # timeout the kernel closes this parent's sole, non-inheritable job handle.
        command = [sys.executable, "-I", "-B", str(Path(__file__).resolve()), "--probe"]
        with subprocess.Popen(command, stdin=subprocess.PIPE, close_fds=True) as child:
            if not kernel.AssignProcessToJobObject(job, wt.HANDLE(int(child._handle))):
                child.kill()
                return 4
            child.communicate(b"S")
        kernel.TerminateJobObject(job, 1)
        info = Accounting()
        deadline = time.monotonic() + 2
        while kernel.QueryInformationJobObject(job, 1, c.byref(info), c.sizeof(info), None):
            if not info.active:
                return child.returncode
            if time.monotonic() >= deadline:
                break
            time.sleep(0.025)
        return 4
    finally:
        kernel.CloseHandle(job)


def main():
    root = Path(__file__).resolve().parent
    if sys.platform != "win32" or sys.version_info[:3] != (3, 13, 17) or not sys.flags.isolated:
        return 1
    if not Path(sys.executable).samefile(root/"python/python.exe"):
        return 1
    os.environ.update(PYTHON_DOTENV_DISABLED="1", PLAYWRIGHT_BROWSERS_PATH="0",
                      ANONYMIZED_TELEMETRY="false", BROWSER_USE_CLOUD_SYNC="false")
    for key in ("BROWSER_MODEL_API_KEY", "BROWSER_MODEL_API_KEY_FILE", "PLAYWRIGHT_NODEJS_PATH"):
        os.environ.pop(key, None)
    args = sys.argv[1:]
    if args != ["--probe"]:
        if len(args) == 2 and args[0] == "--installer":
            with open(args[1], "rb") as installer:
                (root/"installed.sha256").write_bytes(hashlib.file_digest(installer, "sha256").hexdigest().encode())
        elif args:
            return 1
        return supervised_probe()
    if sys.stdin is None or sys.stdin.isatty() or sys.stdin.buffer.read(1) != b"S":
        return 4
    from app.browser_desktop import configure, workstation
    if not workstation():
        return 2
    browser_path = root/"chromium/chrome.exe"
    if not browser_path.is_file():
        return 1
    os.environ["BROWSER_EXECUTABLE_PATH"] = str(browser_path)
    with tempfile.TemporaryDirectory() as work:
        os.environ["BROWSER_USE_CONFIG_DIR"] = str(Path(work)/"browser-use")
        configure(Path(work))
        # Force lazy imports needed by the actual AI runner before swapping versions.
        from browser_use import Agent, Browser, ChatOpenAI, Tools
        from browser_use.llm.deepseek.chat import ChatDeepSeek
        from app.browser_agent import service
        from app.browser_runner import app
        from playwright.sync_api import sync_playwright
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=str(browser_path),
                                         headless=True, chromium_sandbox=True, timeout=25000)
            try:
                page = browser.new_context(offline=True).new_page()
                page.set_content("<button onclick='this.innerText=42'>test</button>")
                page.get_by_role("button").click(timeout=5000)
                if page.get_by_role("button").inner_text() != "42":
                    return 3
            finally:
                browser.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())

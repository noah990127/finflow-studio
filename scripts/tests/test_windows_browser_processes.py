"""Native Windows tests for the installer's browser probe process lifetime."""
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

PROBE = Path(__file__).resolve().parents[2]/"deploy/desktop/windows/check_runtime.py"

# A disposable Python grandchild holds a real Windows file open. The fixture
# needs neither a browser installation nor an interactive company account.
FIXTURE = """
from pathlib import Path
import runpy, subprocess, sys, time

root = Path(__file__).parent
lock = root/"in-use.dll"
mode = sys.argv[1]
if mode == "hold":
    with lock.open("wb"):
        (root/"ready").touch()
        time.sleep(20)
elif mode == "--probe":
    assert sys.stdin.buffer.read(1) == b"S"
    leaf = subprocess.Popen([sys.executable, "-I", "-B", __file__, "hold"])
    while not (root/"ready").exists():
        assert leaf.poll() is None
        time.sleep(.025)
    if (root/"timeout").exists():
        time.sleep(20)
    sys.exit(7)
else:
    run = runpy.run_path(sys.argv[2])["supervised_probe"]
    run.__globals__["__file__"] = __file__
    sys.exit(run())
"""


@unittest.skipUnless(sys.platform == "win32", "requires native Windows file and job semantics")
class InstallerBrowserIsolation(unittest.TestCase):
    def test_probe_exit_and_supervisor_timeout_free_only_the_probe_tree(self):
        for mode in ("exit", "timeout"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as work:
                root = Path(work)
                fixture = root/"probe.py"
                fixture.write_text(FIXTURE, encoding="utf-8")
                if mode == "timeout":
                    (root/"timeout").touch()
                owner = subprocess.Popen([sys.executable, "-I", "-B", fixture, mode, PROBE])
                try:
                    if mode == "timeout":
                        until = time.monotonic() + 10
                        while not (root/"ready").exists() and time.monotonic() < until:
                            self.assertIsNone(owner.poll())
                            time.sleep(.025)
                        self.assertTrue((root/"ready").exists())
                        with self.assertRaises(PermissionError):
                            (root/"in-use.dll").rename(root/"premature")
                        owner.kill()
                        owner.wait(timeout=5)
                    else:
                        self.assertEqual(owner.wait(timeout=10), 7)
                    until = time.monotonic() + 3
                    while True:
                        try:
                            (root/"in-use.dll").rename(root/"released")
                            break
                        except PermissionError:
                            if time.monotonic() >= until:
                                raise
                            time.sleep(.025)
                finally:
                    if owner.poll() is None:
                        owner.kill()
                        owner.wait(timeout=5)

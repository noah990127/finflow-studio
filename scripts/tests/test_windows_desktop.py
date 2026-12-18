from io import BytesIO
from pathlib import Path, PureWindowsPath
import runpy
import tempfile
import unittest
import zipfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
build = runpy.run_path(str(ROOT/"scripts/package-windows-desktop.py"))
site = runpy.run_path(str(ROOT/"scripts/studio_site.py"))


class WindowsInstallerTest(unittest.TestCase):
    def test_only_pinned_windows_artifact_accepted(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder)
            path=root/build["NAME"]
            path.write_bytes(b"MZ"+bytes(2048))
            digest=build["sha"](path)
            manifest=root/"SHA256SUMS"
            manifest.write_text(f"{digest}  {path.name}\n")
            site["check_packages"](root)
            path.write_bytes(b"MZmodified")
            with self.assertRaises(site["Invalid"]):
                site["check_packages"](root)
            path=path.rename(root/path.name.replace("windows","linux"))
            manifest.write_text(f"{build['sha'](path)}  {path.name}\n")
            with self.assertRaises(site["Invalid"]):
                site["check_packages"](root)

    def test_corrupt_offline_cache_and_escaping_archives_are_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder)
            path=root/"python.zip"
            with zipfile.ZipFile(path,"w") as archive:
                archive.writestr("../outside","bad")
            with self.assertRaises(ValueError):
                build["asset"](root,path.name,True)
            with self.assertRaises(ValueError):
                build["unpack"](path,root/"out")
            self.assertFalse((root/"outside").exists())

    def test_lite_uses_only_pinned_runtime_dependencies(self):
        full = build["requirements"](False).splitlines()
        lite = build["requirements"](True).splitlines()
        self.assertEqual(full, (build["FILES"]/"requirements.lock").read_text().splitlines())
        self.assertTrue(set(lite) < set(full))
        self.assertEqual({p.split("==")[0] for p in set(full)-set(lite)}, build["GMAIL_ONLY"])
        names = {p.split("==")[0] for p in lite}
        self.assertTrue({"playwright","browser-use","fastapi","websockets","pillow","cryptography"} <= names)
        self.assertNotIn("google-api-python-client", names)
        with zipfile.ZipFile(BytesIO(build["PACKAGE"]["browser_bundle"]()["runtime.pyz"])) as z:
            self.assertIn("app/browser_agent/installed_chrome.py", z.namelist())

    def test_only_lite_exe_can_accompany_full(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            def publish(*names):
                lines = []
                for name in names:
                    path = root/name
                    path.write_bytes(b"MZ"+name.encode())
                    lines.append(f"{build['sha'](path)}  {name}\n")
                (root/"SHA256SUMS").write_text("".join(lines))
                site["check_packages"](root)
            lite = build["LITE_NAME"]
            publish(lite)
            publish(lite,build["NAME"])
            for invalid in (lite, lite.replace("exe","zip"), lite.replace("windows","linux")):
                with self.assertRaises(site["Invalid"]):
                    publish(lite, build["NAME"], invalid)

    def test_chrome_lookup_rejects_path_overrides_and_unsigned_browsers(self):
        module = runpy.run_path(str(ROOT/"worker-python/app/browser_agent/installed_chrome.py"))
        resolve = module["resolve_chrome"]
        # Only the path selection policy is portable. Signature verification
        # and launch are covered by the Windows acceptance script.
        roots = [PureWindowsPath("C:/Program Files"), PureWindowsPath("C:/Program Files (x86)"),
                 PureWindowsPath("C:/Users/test/AppData/Local")]
        candidates = [base/"Google/Chrome/Application/chrome.exe" for base in roots]
        mapping = dict(zip(module["FOLDERS"], roots))
        trusted = set()
        with (patch.dict("os.environ", {"PATH":"C:/Temp", "BROWSER_EXECUTABLE_PATH":"C:/Temp/chrome.exe"}),
              patch.dict(resolve.__globals__, {"_known_folder":mapping.get, "_trusted_chrome":trusted.__contains__}),
              patch("sys.platform","win32"),
              patch.object(PureWindowsPath,"is_file",lambda path:True,create=True),
              patch.object(PureWindowsPath,"resolve",lambda path,strict:path,create=True)):
            with self.assertRaises(FileNotFoundError):
                resolve()
            trusted.add(candidates[-1])
            self.assertEqual(resolve(), candidates[-1])
            trusted.add(candidates[0])
            self.assertEqual(resolve(), candidates[0])

    def test_wheels_are_fully_pinned(self):
        lock=(build["FILES"]/"requirements.lock").read_text().splitlines()
        self.assertTrue(any(line.startswith("browser-use==0.13.14 ") for line in lock))
        for line in lock:
            self.assertRegex(line,r"^[a-z0-9-]+==[A-Za-z0-9.+]+ --hash=sha256:[0-9a-f]{64}$")

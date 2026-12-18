from pathlib import Path
import runpy
import tempfile
import unittest
import zipfile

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

    def test_wheels_are_fully_pinned(self):
        lock=(build["FILES"]/"requirements.lock").read_text().splitlines()
        self.assertTrue(any(line.startswith("browser-use==0.13.14 ") for line in lock))
        for line in lock:
            self.assertRegex(line,r"^[a-z0-9-]+==[A-Za-z0-9.+]+ --hash=sha256:[0-9a-f]{64}$")

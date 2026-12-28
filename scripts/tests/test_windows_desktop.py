import json
from pathlib import Path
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

    def test_offline_runtime_pins_chromium_and_installs_the_whole_lock(self):
        with tempfile.TemporaryDirectory() as folder:
            cache = Path(folder)
            root = cache/"payload"
            with zipfile.ZipFile(cache/"python.zip","w") as z:
                for name in ("python.exe","python313.dll","python313.zip"):
                    z.writestr(name,name)
            with zipfile.ZipFile(cache/"chromium.zip","w") as z:
                for name in ("chrome.exe","chrome.dll","chrome_elf.dll"):
                    z.writestr(f"ungoogled-chromium_{build['CHROMIUM']}_windows_x64/{name}",name)
            assets = {name:(url,build["sha"](cache/name)) for name,(url,_) in build["ASSETS"].items()}

            def install(command,check):
                self.assertTrue(check)
                self.assertIn("--no-index",command)
                self.assertIn("--require-hashes",command)
                self.assertEqual(Path(command[command.index("-r")+1]).read_bytes(),
                                 (build["FILES"]/"requirements.lock").read_bytes())
                libs = Path(command[command.index("--target")+1])
                for package in ("browser_use","a2a","pypdf","fastapi","win32","websockets","googleapiclient"):
                    (libs/package).mkdir(parents=True)
                for name in ("playwright/driver/node.exe","pydantic_core/_pydantic_core.cp313-win_amd64.pyd"):
                    (libs/name).parent.mkdir(parents=True)
                    (libs/name).touch()

            with patch.dict(build["ASSETS"],assets),patch("subprocess.run",side_effect=install) as pip:
                digest = build["runtime"](root,cache,True)
            pip.assert_called_once()
            self.assertEqual(digest,build["sha"](root/"runtime.json"))
            summary = json.loads((root/"runtime.json").read_bytes())
            for name in ("chromium/chrome.exe","chromium/chrome.dll","chromium/chrome_elf.dll","python/python.exe"):
                self.assertEqual(summary[name],build["sha"](root/name))
            with zipfile.ZipFile(root/"runtime.pyz") as z:
                self.assertIn("app/browser_desktop.py",z.namelist())
                self.assertNotIn("app/browser_agent/installed_chrome.py",z.namelist())

    def test_build_publishes_one_installer_and_refuses_a_mixed_directory(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            output = root/"dist"
            args = ["build","--offline","--cache",str(root/"cache"),"--output",str(output)]

            def installer(stage,options):
                path = stage.parent/"databuddy-local-agent-windows-amd64.exe"
                path.write_bytes(b"MZstandard")
                return path

            with (patch("sys.argv",args), patch.dict("os.environ",{}),
                  patch("sys.stderr"),patch("builtins.print"),
                  patch.dict(build["main"].__globals__,{"build":installer})):
                build["main"]()
                site["check_packages"](output)
                self.assertEqual({p.name for p in output.iterdir()},{build["NAME"],"SHA256SUMS"})
                extra = output/"databuddy-local-agent-windows-amd64-lite.exe"
                extra.write_bytes(b"MZold")
                with self.assertRaises(SystemExit):
                    build["main"]()
                with self.assertRaises(site["Invalid"]):
                    site["check_packages"](output)
                with (output/"SHA256SUMS").open("a") as manifest:
                    manifest.write(f"{build['sha'](extra)}  {extra.name}\n")
                with self.assertRaises(site["Invalid"]):
                    site["check_packages"](output)

    def test_wheels_are_fully_pinned(self):
        lock=(build["FILES"]/"requirements.lock").read_text().splitlines()
        self.assertTrue(any(line.startswith("google-api-python-client==") for line in lock))
        self.assertTrue(any(line.startswith("browser-use==0.13.14 ") for line in lock))
        for line in lock:
            self.assertRegex(line,r"^[a-z0-9-]+==[A-Za-z0-9.+]+ --hash=sha256:[0-9a-f]{64}$")

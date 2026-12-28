"""Release-profile and publication invariants. No workstation program is run."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[2]
api = runpy.run_path(str(ROOT/"scripts/enterprise_desktop.py"))
Invalid = api["Invalid"]


class EnterpriseRelease(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.channel = self.root/"channel"
        self.source = self.root/"private"
        self.source.mkdir()
        self.profile = self.source/"release.json"
        self.desktop = self.source/"desktop"
        self.desktop.mkdir()
        self.fields = dict(schema="desktop-release/v1",protocol="welink-cli/v1",studio="https://studio.example",
                           signer=str(Path(sys.executable).resolve()), cache=str(self.root/"cache"),
                           channel=str(self.channel), aliases=[],inputs={"adapter.exe":"0"*64})

    def load(self,**changes):
        self.profile.write_text(json.dumps({**self.fields,**changes}))
        return api["profile"](self.profile)

    def test_schema_and_paths_are_closed(self):
        for extra in (dict(secret="not-allowed"),dict(protocol="welink-cli/v2"),dict(aliases=["alice","alice"]),
                      dict(aliases=["user@example"]),dict(aliases=["a"]*21),dict(studio="https://host/path"),
                      dict(studio="https://user@host"),dict(studio="http://host"),dict(studio="https://x:0"),
                      dict(cache=str(ROOT)),dict(channel=str(self.desktop)),dict(signer="relative"),
                      dict(inputs={"../adapter.exe":"0"*64}),dict(inputs={"adapter.exe":"0"*64,"password":"1"*64})):
            with self.subTest(extra=list(extra)),self.assertRaises(Invalid):
                self.load(**extra)
        with self.assertRaises(Invalid):
            self.profile.write_text('{"schema":1,"schema":1}')
            api["profile"](self.profile)

    def test_policy_never_embeds_private_paths_or_server_settings(self):
        p = self.load(aliases=["ops","help"])
        self.assertEqual(json.loads(p.policy),dict(aliases=["help","ops"],protocol=self.fields["protocol"],
                                                   files=self.fields["inputs"]))
        self.assertEqual(p.policy,self.load(aliases=["help","ops"]).policy)

    def test_reject_extra_files_changed_inputs_and_links_before_signing(self):
        p = self.load()
        adapter = self.desktop/"adapter.exe"
        adapter.write_bytes(b"MZ")
        with self.assertRaises(Invalid):
            api["snapshot"](p)
        (self.desktop/"credentials").touch()
        with self.assertRaises(Invalid):
            api["snapshot"](p)
        (self.desktop/"credentials").unlink()
        adapter.unlink()
        adapter.symlink_to(self.profile)
        with self.assertRaises(Invalid):
            api["snapshot"](p)
        with self.assertRaises(Invalid):
            api["validate_ca"](b"-----BEGIN PRIVATE KEY-----\n")
        with self.assertRaises(Invalid):
            api["validate_ca"](b"-----BEGIN CERTIFICATE-----\nYQ==\n-----END CERTIFICATE-----\n#pass")

    def test_concurrent_writer_rejected_and_failure_releases_lock(self):
        with self.assertRaises(RuntimeError),api["exclusive"](self.channel):
            with self.assertRaises(Invalid),api["exclusive"](self.channel):
                self.fail("second writer admitted")
            raise RuntimeError()
        with api["exclusive"](self.channel):
            self.assertFalse((self.channel/"current.json").exists())

    def test_one_signed_candidate_and_no_rollback_to_mixed_packages(self):
        p = self.load()
        name = "databuddy-local-agent-windows-amd64.exe"
        release = self.channel/"releases"/"v1"
        release.mkdir(parents=True)

        def installer(stage,args,*,enterprise):
            self.assertRegex(args.update_stamp,r"^db1-[a-f0-9]{64}-[1-9][0-9]{18}-full$")
            (stage.parent/name).write_bytes(b"MZstandard")

        with (patch.dict(api["BUILD"],{"build":installer}), patch.dict("os.environ",{}),
              patch.dict(api["build"].__globals__,{"source":lambda:"revision"})):
            receipt = api["build"](p,"v1","revision",{},release)
        packages = release/"packages"
        verify = Mock()
        with patch.dict(api["candidate"].__globals__,{"invoke":verify}):
            self.assertEqual(api["candidate"](p,"v1",receipt["sha256"]),(packages,receipt))
        verify.assert_called_once_with(p.signer,"verify-v1",packages/name)

        # Even an independently pinned manifest cannot authorize the old pair of installers.
        extra = packages/"databuddy-local-agent-windows-amd64-lite.exe"
        extra.write_bytes(b"MZold")
        sums = packages/"SHA256SUMS"
        with sums.open("a") as f:
            f.write(f"{api['sha'](extra)}  {extra.name}\n")
        receipt["sha256"] = api["sha"](sums)
        (release/"receipt.json").write_bytes(api["canonical"](receipt))
        with self.assertRaises(Invalid):
            api["release"](p,"v1",receipt["sha256"])

    def test_active_pointer_cannot_redirect_or_override_manifest(self):
        p = self.load()
        with api["exclusive"](self.channel):
            for bad in ("../a","", "a/b","./","..", "v"*65):
                with self.assertRaises(Invalid):
                    api["release"](p,bad)
            packages = self.channel/"releases"/"v1"/"packages"
            packages.mkdir(parents=True)
            sums = packages/"SHA256SUMS"
            sums.write_bytes(b"test")
            pin = dict(version=1,release="v1",sha256=hashlib.sha256(b"test").hexdigest(),previous=None)
            api["switch"](self.channel,pin)
            active = api["SITE"]["active_desktop"]
            self.assertEqual(active(self.channel),(packages,pin))
            sums.write_bytes(b"tampered")
            with self.assertRaises(Invalid):
                active(self.channel)
            api["switch"](self.channel,dict(pin,release="../v1"))
            with self.assertRaises(Invalid):
                active(self.channel)
            if os.name=="posix":
                self.assertFalse((self.channel/"current.json").stat().st_mode & 0o077)

#!/usr/bin/env python3
"""Build portable workstation ZIPs and SHA-256 manifest, optionally signing both Windows EXEs."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
AGENT = ROOT / "local-agent"
DEFAULT = ("windows-amd64", "linux-amd64")
TARGETS = (*DEFAULT, "linux-arm64", "windows-arm64", "darwin-amd64", "darwin-arm64")
WINDOWS_HELPER = "Databuddy-Assistant.exe"


def go(env, *args):
    try:
        return subprocess.check_output(["go", *args], cwd=AGENT, env=env, text=True).strip()
    except FileNotFoundError:
        raise SystemExit("Go 1.26 or newer is required on PATH") from None
    except subprocess.CalledProcessError as error:
        raise SystemExit(f"go {args[0]} failed on {env['GOOS']}/{env['GOARCH']} "
                         f"(exit {error.returncode})") from None


def notices(env):
    """Distribute the toolchain and linked module notices with each binary."""
    root = Path(go(env, "env", "GOROOT"))
    parts = [go(env, "env", "GOVERSION"), (root / "LICENSE").read_text(encoding="utf-8")]
    template = '{{if and .Module (not .Module.Main)}}{{.Module.Path}} {{.Module.Version}}{{"\\t"}}{{.Module.Dir}}{{end}}'
    modules = go(env, "list", "-mod=readonly", "-deps", "-f", template, ".")
    for line in sorted(set(modules.splitlines())):
        name, directory = line.split("\t", 1)
        for filename in ("LICENSE", "LICENSE.txt", "LICENSE.md"):
            path = Path(directory) / filename
            if path.is_file():
                parts.extend([name, path.read_text(encoding="utf-8")])
                break
        else:
            raise SystemExit(f"Missing third-party license for {name}")
    return "\n\n".join(parts).encode()


def sign_windows(signer, output, unsigned):
    """The trusted, separately installed signer owns the PKI policy and verification."""
    # Do not pass the build environment (e.g. registry and service tokens) to the signer.
    keys = {"PATH", "HOME", "SYSTEMROOT", "WINDIR", "USERPROFILE", "APPDATA", "LOCALAPPDATA",
            "XDG_CONFIG_HOME", "XDG_RUNTIME_DIR", "TEMP", "TMP", "TMPDIR", "LANG"}
    env = {k: v for k, v in os.environ.items() if k.upper() in keys}
    path = output.resolve(strict=True)
    previous = unsigned
    for action in ("sign-v1", "verify-v1"):
        try:
            subprocess.run([str(signer), action, str(path)], env=env, cwd=signer.parent,
                           check=True, timeout=300, stdin=subprocess.DEVNULL,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if path.is_symlink() or not path.is_file():
                raise ValueError()
            data = path.read_bytes()
            if (action == "sign-v1" and (data == unsigned or not data.startswith(b"MZ"))) or (
                    action == "verify-v1" and data != previous):
                raise ValueError()
            previous = data
        except (OSError, ValueError, subprocess.SubprocessError):
            raise SystemExit(f"Enterprise {action} failed for {path.name}; refusing to publish") from None
    return previous


def executable(env, output, flags, signer=None):
    go(env, "build", "-mod=readonly", "-trimpath", "-buildvcs=false",
       f"-ldflags={flags}", "-o", str(output), ".")
    data = output.read_bytes()
    return sign_windows(signer, output, data) if signer else data


def browser_bundle():
    root = ROOT/"worker-python"
    files = ["app/__init__.py","app/_desktop_boundary.py","app/browser_desktop.py",
             "app/browser_pool/__init__.py","app/browser_pool/desktop.py",
             "app/runtime/__init__.py","app/runtime/interruptions.py"]
    for folder in ("browser_agent","browser_runner"):
        files.extend(sorted(f.relative_to(root).as_posix() for f in (root/"app"/folder).glob("*.py")))
    data = io.BytesIO()
    with zipfile.ZipFile(data,"w") as archive:
        archive.writestr(zipfile.ZipInfo("__main__.py"),
                         "from app.browser_desktop import managed_main\nmanaged_main()\n")
        for name in files:
            path = root/name
            if path.is_symlink() or not path.resolve().is_relative_to(root):
                raise SystemExit("Refusing linked browser component")
            archive.writestr(zipfile.ZipInfo(name),path.read_bytes())
    return {"runtime.pyz":data.getvalue(),"install.py":(ROOT/"deploy/desktop/install.py").read_bytes(),
            **{name:(root/name).read_bytes() for name in
               ("desktop-browser-requirements.txt","browser-agent-requirements.txt")}}


def build(directory, target, version, windows_signer=None, studio=None, embedded=None, lite=False, enterprise=None, update=None):
    system, arch = target.split("-")
    env = dict(os.environ, GOOS=system, GOARCH=arch, CGO_ENABLED="0",
               GOFLAGS="", GOWORK="off", GOTOOLCHAIN="local")
    binary = "local-agent.exe" if system == "windows" else "local-agent"
    flags = f"-s -w -X main.version={version}"
    if studio:
        flags += f" -X main.studioOrigin={studio}"
    if embedded:
        flags += f" -X main.embeddedManifest={embedded}"
    if update:
        if not enterprise or not re.fullmatch(r"db1-[0-9a-f]{64}-[1-9][0-9]{18}-(lite|full)", update):
            raise ValueError("Invalid enterprise update stamp")
        flags += " -X main.updateStamp="+update
    if enterprise:
        if not (embedded and studio and windows_signer and system == "windows"
                and re.fullmatch(r"[0-9a-f]{64}", enterprise)):
            raise ValueError("Enterprise desktop requires a signed embedded Windows runtime")
        flags += " -X main.enterpriseDigest="+enterprise
    if lite:
        if system != "windows" or not embedded:
            raise ValueError("Lite requires an embedded Windows runtime")
        flags += " -X main.systemChrome=1"
    files = browser_bundle()
    flags += " -X main.browserSHA256="+hashlib.sha256(files["runtime.pyz"]).hexdigest()
    if system != "windows":
        files["Start.sh"]=(ROOT/"deploy/desktop/Start.sh").read_bytes()
    helper_digest = None
    if system == "windows":
        # The interactive installer only accepts its own release's GUI helper.
        helper = executable(env, directory / WINDOWS_HELPER, flags + " -H windowsgui", windows_signer)
        files[WINDOWS_HELPER] = helper
        helper_digest = hashlib.sha256(helper).hexdigest()
        flags += f" -X main.helperSHA256={helper_digest}"
        for name in ("Start.cmd", "Settings.cmd"):
            launcher = (ROOT / "deploy/desktop" / name).read_text(encoding="ascii")
            files[name] = launcher.replace("\n", "\r\n").encode("ascii")

    # Explicit allowlist only. Never archive a working directory or a paired device.
    guide = (ROOT / "docs/teamops-device-install.md").read_text(encoding="utf-8")
    sample = json.loads((AGENT / "welink.example.json").read_text(encoding="utf-8"))
    if sample != {"exportDir": "/absolute/path/to/private/welink-exports"}:
        raise SystemExit("Restore the clean, export-only welink.example.json before packaging")
    files[binary] = executable(env, directory / binary, flags, windows_signer if system == "windows" else None)
    # Go's -X ignores missing symbols. Catch a stale linker variable before release.
    if helper_digest and helper_digest.encode("ascii") not in files[binary]:
        raise SystemExit("Windows installer is missing the packaged helper's SHA-256")
    files.update({
        "README.md": guide.replace("](../local-agent/CONNECTOR.md)", "](CONNECTOR.md)").encode(),
        "CONNECTOR.md": (AGENT / "CONNECTOR.md").read_bytes(),
        "welink.example.json": (json.dumps(sample, indent=2) + "\n").encode(),
        "THIRD-PARTY-NOTICES.txt": notices(env),
    })

    archive = directory / f"databuddy-local-agent-{target}.zip"
    with zipfile.ZipFile(archive, "w") as package:
        for name, data in files.items():
            # Fixed metadata keeps independent builds comparable.
            item = zipfile.ZipInfo(name)
            item.create_system = 3
            item.external_attr = (0o100755 if name in (binary, WINDOWS_HELPER, "Start.sh") else 0o100644) << 16
            package.writestr(item, data, compress_type=zipfile.ZIP_DEFLATED)
    return archive


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "artifacts/teamops-device")
    parser.add_argument("--target", action="append", choices=TARGETS,
                        help="Repeat to select platforms. Default: Windows and Linux amd64.")
    parser.add_argument("--studio",help="Pin the employee-facing Studio HTTPS origin in this release")
    parser.add_argument("--version", default="dev", help="Release identifier embedded in --version")
    parser.add_argument("--windows-signer", type=Path,
                        help="Absolute external program implementing sign-v1 and verify-v1 for each Windows EXE")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9.+_-]{0,63}", args.version):
        parser.error("invalid version identifier")
    if args.studio is not None:
        if not re.fullmatch(r"https://[a-zA-Z0-9.-]+(?::[0-9]{1,5})?",args.studio):
            parser.error("--studio must be an HTTPS origin without path, query or credentials")
        try:
            if urlsplit(args.studio).port == 0:
                parser.error("Invalid HTTPS port")
        except ValueError:
            parser.error("Invalid HTTPS port")
    targets = dict.fromkeys(args.target or DEFAULT)
    signer = args.windows_signer
    if signer:
        if not any(target.startswith("windows-") for target in targets):
            parser.error("--windows-signer requires a Windows target")
        if (not signer.is_absolute() or signer.is_symlink() or not signer.is_file()
                or not os.access(signer, os.X_OK) or signer.resolve().is_relative_to(ROOT)
                or signer.suffix.lower() in (".cmd", ".bat")):
            parser.error("--windows-signer must be an absolute executable outside this checkout")
        signer = signer.resolve()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output) as staging:
        directory = Path(staging)
        archives = [build(directory, target, args.version, signer, args.studio) for target in targets]
        manifest = directory / "SHA256SUMS"
        with manifest.open("w", encoding="ascii", newline="\n") as stream:
            for file in archives:
                digest = hashlib.sha256(file.read_bytes()).hexdigest()
                stream.write(f"{digest}  {file.name}\n")
        for file in [*archives, manifest]:
            print(file.replace(output / file.name))


if __name__ == "__main__":
    main()

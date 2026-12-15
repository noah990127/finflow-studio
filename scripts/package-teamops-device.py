#!/usr/bin/env python3
"""Build unsigned, portable Databuddy workstation ZIPs and their SHA-256 manifest."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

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


def executable(env, output, flags):
    go(env, "build", "-mod=readonly", "-trimpath", "-buildvcs=false",
       f"-ldflags={flags}", "-o", str(output), ".")
    # Enterprise builds must sign and timestamp each EXE here, before hashing it.
    return output.read_bytes()


def build(directory, target, version):
    system, arch = target.split("-")
    env = dict(os.environ, GOOS=system, GOARCH=arch, CGO_ENABLED="0",
               GOFLAGS="", GOWORK="off", GOTOOLCHAIN="local")
    binary = "local-agent.exe" if system == "windows" else "local-agent"
    flags = f"-s -w -X main.version={version}"
    files = {}
    helper_digest = None
    if system == "windows":
        # The interactive installer only accepts its own release's GUI helper.
        helper = executable(env, directory / WINDOWS_HELPER, flags + " -H windowsgui")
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
    files[binary] = executable(env, directory / binary, flags)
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
            item.external_attr = (0o100755 if name in (binary, WINDOWS_HELPER) else 0o100644) << 16
            package.writestr(item, data, compress_type=zipfile.ZIP_DEFLATED)
    return archive


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "artifacts/teamops-device")
    parser.add_argument("--target", action="append", choices=TARGETS,
                        help="Repeat to select platforms. Default: Windows and Linux amd64.")
    parser.add_argument("--version", default="dev", help="Release identifier embedded in --version")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9.+_-]{0,63}", args.version):
        parser.error("invalid version identifier")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output) as staging:
        directory = Path(staging)
        archives = [build(directory, target, args.version)
                    for target in dict.fromkeys(args.target or DEFAULT)]
        manifest = directory / "SHA256SUMS"
        with manifest.open("w", encoding="ascii", newline="\n") as stream:
            for file in archives:
                digest = hashlib.sha256(file.read_bytes()).hexdigest()
                stream.write(f"{digest}  {file.name}\n")
        for file in [*archives, manifest]:
            print(file.replace(output / file.name))


if __name__ == "__main__":
    main()

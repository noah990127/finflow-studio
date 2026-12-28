#!/usr/bin/env python3
"""Build a per-user, offline x64 installer on Linux or Windows (Go, pip and NSIS 3)."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
FILES = ROOT/"deploy/desktop/windows"
PACKAGE = runpy.run_path(str(ROOT/"scripts/package-teamops-device.py"))
NAME = "databuddy-local-agent-windows-amd64.exe"
CHROMIUM = "159.0.8154.58-1.1"
ASSETS = {
    "python.zip": ("https://www.python.org/ftp/python/3.13.17/python-3.13.17-embed-amd64.zip",
                   "9e35319bffedab8b36ad44d8f377cb4f1733bcec257a0b6d04d94f01486ddb38"),
    "chromium.zip": ("https://github.com/ungoogled-software/ungoogled-chromium-windows/releases/download/"
                     f"{CHROMIUM}/ungoogled-chromium_{CHROMIUM}_windows_x64.zip",
                     "2d0d7967644adf1c96c668bb998fef14ff631c7cfc6ccd9af451a7dd49326d83"),
}


def sha(path):
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def asset(cache, name, offline):
    url, digest = ASSETS[name]
    path = cache/name
    if not path.exists() and not offline:
        with tempfile.TemporaryDirectory(dir=cache) as work:
            tmp = Path(work)/name
            with urllib.request.urlopen(url, timeout=120) as response, tmp.open("xb") as dest:
                shutil.copyfileobj(response, dest)
            if sha(tmp) != digest:
                raise ValueError(f"Unrecognized {name}")
            tmp.replace(path)
    if path.is_symlink() or not path.is_file() or sha(path) != digest:
        raise ValueError(f"Missing or corrupt {name}")
    return path


def unpack(archive, dest, prefix=""):
    with zipfile.ZipFile(archive) as z:
        for entry in z.infolist():
            if entry.is_dir():
                continue
            name = entry.filename.removeprefix(prefix)
            if (not entry.filename.startswith(prefix) or "\\" in name or ":" in name
                    or any(p in ("", ".", "..") for p in name.split("/"))):
                raise ValueError("Unexpected runtime path")
            path = dest/name
            path.parent.mkdir(parents=True, exist_ok=True)
            with z.open(entry) as src, path.open("xb") as out:
                shutil.copyfileobj(src, out)


def runtime(root, cache, offline):
    py = root/"python"
    unpack(asset(cache, "python.zip", offline), py)
    unpack(asset(cache, "chromium.zip", offline), root/"chromium",
           f"ungoogled-chromium_{CHROMIUM}_windows_x64/")
    # Embedded Python ignores PYTHONPATH. List the app archive explicitly so
    # Python's isolated mode and the installer smoke check resolve the same code.
    (py/"python313._pth").write_text("python313.zip\n.\nLib/site-packages\n../runtime.pyz\nimport site\n",
                                      encoding="ascii")
    libs = py/"Lib/site-packages"
    lock = root/"requirements.lock"
    shutil.copyfile(FILES/"requirements.lock", lock)
    wheels = cache/"wheels"
    flags = ["--disable-pip-version-check","--no-cache-dir","--no-deps","--require-hashes",
             "--only-binary=:all:","--platform","win_amd64","--implementation","cp",
             "--python-version","3.13.17","--abi","cp313","-r",str(lock)]
    pip = [sys.executable,"-I","-m","pip"]
    if not offline:
        subprocess.run([*pip,"download",*flags,"--dest",wheels],check=True)
    subprocess.run([*pip,"install",*flags,"--no-index","--find-links",wheels,"--no-compile",
                    "--target",libs],check=True)
    # Host-specific entry point scripts are neither needed nor portable.
    for sub in ("bin","Scripts"):
        if (libs/sub).is_dir():
            shutil.rmtree(libs/sub)
    for package in ("browser_use","a2a","playwright","pypdf","fastapi","win32","websockets","googleapiclient"):
        if not (libs/package).is_dir():
            raise ValueError(f"Missing {package}")
    if not (libs/"pydantic_core/_pydantic_core.cp313-win_amd64.pyd").is_file():
        raise ValueError("Expected native Windows wheels")
    shutil.copyfile(FILES/"check_runtime.py",root/"check_runtime.py")
    (root/"runtime.pyz").write_bytes(PACKAGE["browser_bundle"]()["runtime.pyz"])
    (root/"databuddy.desktop").write_text("Databuddy desktop x64\n",encoding="ascii")
    (root/"RUNTIME-SOURCES.txt").write_text(
        "\n".join(f"{digest}  {url}" for url,digest in ASSETS.values())+
        "\nChromium licenses: chrome://credits"
        "\nPython: python/LICENSE.txt\n"
        "Python packages: requirements.lock and python/Lib/site-packages/*.dist-info\n",encoding="ascii")
    important = ["runtime.pyz","python/python.exe","python/python313.dll","python/python313.zip",
                 "python/python313._pth","python/Lib/site-packages/playwright/driver/node.exe",
                 "chromium/chrome.exe","chromium/chrome.dll","chromium/chrome_elf.dll"]
    summary = root/"runtime.json"
    summary.write_text(json.dumps({file:sha(root/file) for file in important}),encoding="ascii")
    return sha(summary)


def build(stage, args, *, enterprise=None):
    payload = stage/"payload"
    payload.mkdir()
    digest = runtime(payload,args.cache,args.offline)
    policy = update = None
    if enterprise is not None:
        update = args.update_stamp
        root = payload/"enterprise"
        root.mkdir()
        for name, data in enterprise.items():
            if name not in ("adapter.exe", "welink.exe", "root.pem", "policy.json"):
                raise ValueError("Unknown enterprise component")
            (root/name).write_bytes(data)
        policy = sha(root/"policy.json")
    bundle = PACKAGE["build"](stage,"windows-amd64",args.version,args.windows_signer,args.studio,
                              digest,enterprise=policy,update=update)
    with zipfile.ZipFile(bundle) as archive:
        for name in ("local-agent.exe","Databuddy-Assistant.exe","README.md",
                     "THIRD-PARTY-NOTICES.txt","CONNECTOR.md"):
            data = archive.read(name)
            if name.endswith(".exe") and digest.encode() not in data:
                raise ValueError("Runtime digest missing from helper")
            if policy and name.endswith(".exe") and (policy.encode() not in data or args.studio.encode() not in data or update.encode() not in data):
                raise ValueError("Missing enterprise policy pin")
            (payload/name).write_bytes(data)
    shutil.copyfile(FILES/"setup.nsi",stage/"setup.nsi")
    switch="/" if os.name=="nt" else "-"
    subprocess.run(["makensis",switch+"V2",switch+"INPUTCHARSET","UTF8",
                    switch+"DVERSION="+args.version,*([switch+"DUPDATE="+update] if update else []),
                    "setup.nsi"],cwd=stage,check=True)
    installer=stage/NAME
    if args.windows_signer:
        PACKAGE["sign_windows"](args.windows_signer,installer,installer.read_bytes())
    if not 100*1024**2 < installer.stat().st_size <= 512*1024**2:
        raise ValueError("Unexpected installer size")
    result = installer.replace(stage.parent/installer.name)
    print(f"{result.name}: {result.stat().st_size} bytes", flush=True)
    return result


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache",required=True,type=Path,help="Trusted build cache, separate from distribution")
    parser.add_argument("--output",type=Path,default=ROOT/"artifacts/windows-desktop")
    parser.add_argument("--offline",action="store_true")
    parser.add_argument("--studio",help="Approved workplace HTTPS origin. Otherwise prompt once on first launch.")
    parser.add_argument("--version",default="1.1.0")
    parser.add_argument("--windows-signer",type=Path,help="Approved external sign-v1/verify-v1 provider")
    args=parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9.+_-]{0,63}",args.version):
        parser.error("Invalid release identifier")
    if args.studio is not None:
        if not re.fullmatch(r"https://[a-zA-Z0-9.-]+(?::[0-9]{1,5})?",args.studio):
            parser.error("Expected an HTTPS origin")
        try:
            if urllib.parse.urlsplit(args.studio).port==0:
                parser.error("Invalid HTTPS port")
        except ValueError:
            parser.error("Invalid HTTPS port")
    signer=args.windows_signer
    if signer and (not signer.is_absolute() or signer.is_symlink() or not signer.is_file()
                   or signer.resolve().is_relative_to(ROOT) or not os.access(signer,os.X_OK)
                   or signer.suffix.lower() in (".cmd",".bat")):
        parser.error("Use an approved external signer")
    if args.offline:
        os.environ["GOPROXY"]="off"
    args.cache=args.cache.resolve()
    args.output=args.output.resolve()
    if args.cache.is_relative_to(args.output):
        parser.error("Keep build inputs outside distribution")
    args.cache.mkdir(parents=True, exist_ok=True)
    args.output.mkdir(parents=True,exist_ok=True)
    if any(p.name not in (NAME,"SHA256SUMS") or p.is_symlink() or not p.is_file()
           for p in args.output.iterdir()):
        parser.error("Use a clean distribution directory for the Windows x64 installer")
    with tempfile.TemporaryDirectory(dir=args.output) as work:
        with tempfile.TemporaryDirectory(dir=work) as stage:
            installer = build(Path(stage), args)
        manifest = Path(work)/"SHA256SUMS"
        manifest.write_text(f"{sha(installer)}  {NAME}\n", encoding="ascii", newline="\n")
        for path in (installer, manifest):
            path.replace(args.output/path.name)
        print((args.output/"SHA256SUMS").read_text().strip())


if __name__=="__main__":
    main()

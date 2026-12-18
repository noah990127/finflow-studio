"""Build a source-only employee runtime. No user data, server credentials or private page snapshots."""
import argparse
import hashlib
from pathlib import Path
from urllib.parse import urlsplit
import zipfile

base = Path(__file__).resolve().parents[1]/"worker-python"
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("archive",type=Path)
parser.add_argument("--studio")
args = parser.parse_args()
if args.studio:
    url=urlsplit(args.studio)
    if (url.scheme!="https" or not url.hostname or url.username or url.password
        or url.path not in ("","/") or url.query or url.fragment or any(c.isspace() for c in args.studio)):
        parser.error("Expected a Studio HTTPS origin without credentials")
files = [
    "desktop_start.py","desktop-browser-requirements.txt","browser-agent-requirements.txt",
    "app/__init__.py","app/_desktop_boundary.py","app/browser_desktop.py","app/browser_startup.py",
    "app/browser_pool/__init__.py","app/browser_pool/desktop.py",
    "app/runtime/__init__.py","app/runtime/interruptions.py",
]
for package in ["browser_agent","browser_runner"]:
    files.extend(sorted(p.relative_to(base).as_posix() for p in (base/"app"/package).glob("*.py")))
with zipfile.ZipFile(args.archive,"x",zipfile.ZIP_DEFLATED) as out:
    for name in files:
        path=base/name
        if path.is_symlink() or not path.resolve().is_relative_to(base):
            parser.error("Refusing linked input")
        out.write(path,name)
    if args.studio:
        out.writestr("studio-address.txt",args.studio)
    out.writestr("Start.cmd",'@echo off\r\n"%~dp0.venv\\Scripts\\python.exe" -I "%~dp0desktop_start.py"\r\nif errorlevel 1 pause\r\n')
    out.writestr("Start.sh",'#!/bin/sh\nset -e\ncd "$(dirname "$0")"\nexec .venv/bin/python -I desktop_start.py\n')
print(hashlib.sha256(args.archive.read_bytes()).hexdigest(),args.archive.name)

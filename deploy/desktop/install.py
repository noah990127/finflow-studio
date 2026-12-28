"""Install the browser component in the same per-user profile as the login helper."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import venv

ROOT = Path(__file__).resolve().parent


def profile():
    if os.name == "nt":
        base = Path(os.environ["APPDATA"])
    elif sys.platform == "darwin":
        base = Path.home()/"Library/Application Support"
    else:
        base = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home()/".config")
    if not base.is_absolute():
        raise ValueError("Invalid user profile")
    return base/"Databuddy"/"local-agent"


def private(path):
    path.mkdir(mode=0o700,parents=True,exist_ok=True)
    if path.is_symlink() or (os.name!="nt" and (path.stat().st_mode & 0o077 or path.stat().st_uid!=os.geteuid())):
        raise ValueError("Please secure your user profile")


def save(path,data):
    if path.is_symlink():
        raise ValueError("Unsafe profile")
    if path.is_file() and path.read_bytes()==data:
        return
    tmp=path.with_suffix(".new")
    with tmp.open("xb") as file:
        file.write(data)
    tmp.replace(path)


def install(runtime):
    os.umask(0o077)
    data=(ROOT/"runtime.pyz").read_bytes()
    base=profile()
    dest=base/"browser"/hashlib.sha256(data).hexdigest()
    for path in (base,dest.parent,dest):
        private(path)
    if runtime:
        python=Path(runtime)
        if not python.is_absolute():
            raise ValueError("Provide the absolute path to the approved desktop Python")
    else:
        env=dest/"venv"
        python=env/("Scripts/python.exe" if os.name=="nt" else "bin/python")
        if not (dest/"python.path").exists() or not python.is_file():
            print("Preparing desktop components...",flush=True)
            venv.create(env,with_pip=True)
            subprocess.run([python,"-I","-m","pip","install","--disable-pip-version-check",
                            "--only-binary=:all:","-r",ROOT/"desktop-browser-requirements.txt"],check=True)
    # An administrator-supplied interpreter bypasses pip. Check it before changing the
    # active runtime pointer so a failed upgrade cannot silently break larger uploads.
    subprocess.run([python,"-I","-c","import sys, browser_use, playwright, pypdf, a2a, fastapi, websockets, httpx; "
                    "from importlib.metadata import version; "
                    "assert sys.version_info[:2]==(3,12); "
                    "assert (1,66)<=tuple(map(int,version('playwright').split('.')[:2]))<(2,0), "
                    "'Desktop browser requires Playwright >=1.66,<2'"],check=True,cwd=dest)
    save(dest/"runtime.pyz",data)
    save(dest/"python.path",str(python).encode())


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--runtime",default=os.getenv("DATABUDDY_DESKTOP_PYTHON"))
    try:
        install(parser.parse_args().runtime)
    except (ValueError,OSError,subprocess.SubprocessError):
        sys.exit("Desktop setup failed. Check the approved Python 3.12 runtime, wheel repository and user profile.")

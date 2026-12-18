"""Employee launcher. Install the package in a permanent, trusted directory."""
import os
from pathlib import Path
import sys

root = Path(__file__).resolve().parent
sys.path.insert(0, str(root))
if len(sys.argv)==1:
    if (Path.home()/".databuddy/browser-desktop/browser.json").exists():
        sys.argv.append("run")
    else:
        site = root/"studio-address.txt"
        address = site.read_text(encoding="utf-8").strip() if site.is_file() else input("工作台 HTTPS 地址：").strip()
        sys.argv.extend(["pair","--studio",address])
        if input("登录电脑后自动连接？[Y/n] ").strip().lower() not in ("n","no"):
            sys.argv.append("--autostart")

from app.browser_desktop import main
main()

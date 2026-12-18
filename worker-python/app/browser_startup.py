"""Current user's desktop login, never a daemon or system service."""
import os
from pathlib import Path
import plistlib
import subprocess
import sys


def set_startup(enabled):
    launcher = Path(__file__).resolve().parents[1]/"desktop_start.py"
    if enabled and not launcher.is_file():
        raise ValueError("请使用完整的本机浏览器安装目录")
    executable = Path(sys.executable).absolute()
    args = [str(executable), "-I", str(launcher), "run"]
    if sys.platform == "win32":
        import winreg
        args[0] = str(executable.with_name("pythonw.exe"))
        command = subprocess.list2cmdline(args)
        if enabled and (not Path(args[0]).is_file() or len(command)>260):
            raise ValueError("未找到 pythonw 或安装路径过长，请调整后再启用登录自启")
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER,r"Software\Microsoft\Windows\CurrentVersion\Run") as key:
            if enabled:
                winreg.SetValueEx(key,"DatabuddyBrowser",0,winreg.REG_SZ,command)
            else:
                try:
                    winreg.DeleteValue(key,"DatabuddyBrowser")
                except FileNotFoundError:
                    pass
        return
    if sys.platform == "darwin":
        path = Path.home()/"Library/LaunchAgents/com.databuddy.browser.plist"
        content = plistlib.dumps(dict(Label="com.databuddy.browser",ProgramArguments=args,RunAtLoad=True,
                                     LimitLoadToSessionType="Aqua"))
    else:
        path = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home()/".config")/"autostart/databuddy-browser.desktop"
        if any(any(c in a for c in '\n\r\\"$%') for a in args):
            raise ValueError("请使用不含特殊字符的安装目录")
        command = " ".join('"'+part+'"' for part in args)
        content = ("[Desktop Entry]\nType=Application\nName=Databuddy Browser\nTerminal=false\nExec="+command+"\n").encode()
    if not enabled:
        path.unlink(missing_ok=True)
        return
    path.parent.mkdir(parents=True,exist_ok=True,mode=0o700)
    temporary = path.with_suffix(".new")
    with temporary.open("xb") as handle:
        handle.write(content)
    temporary.replace(path)

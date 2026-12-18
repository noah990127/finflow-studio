"""Server-only process boundary. Keep the worker and independently packaged bridge copies identical."""
import os
import re
import shutil
import sys

_ERROR = "WeLink CLI is desktop-only. Use the paired employee device."
_SETTING = re.compile(
    r"(?i)(?:^|[_.-])(?:we[-_.]?link[_.-]?(?:cli|home|bin|exe|path|profile|session|cookie|login|config|adapter|command)|databuddy[_.-]local[_.-]agent)(?:[_.-]|$)"
)
_DESKTOP = re.compile(r"(?i)we[-_.]?link|(?:databuddy[-_.]?)?local[-_.]agent")
_SHELLS = {"sh", "bash", "dash", "zsh", "ksh", "cmd", "powershell", "pwsh", "env", "busybox",
           "python", "python3", "node", "perl", "ruby", "sudo", "nohup", "timeout"}
_INSTALLED = False


def _check_launch(event, args):
    if event not in ("subprocess.Popen", "os.system", "os.exec", "os.posix_spawn", "os.spawn"):
        return
    if event == "os.system":
        if _DESKTOP.search(os.fsdecode(args[0])):
            raise PermissionError(_ERROR)
        return
    offset = int(event == "os.spawn")
    program, argv = args[offset:offset+2]
    if program is None or isinstance(program, int):
        raise PermissionError(_ERROR)
    program = os.fsdecode(program)
    env = args[-1]
    if env and any(_SETTING.search(os.fsdecode(k)) for k in env):
        raise PermissionError(_ERROR)
    path = None
    if env:
        path = env.get("PATH")
        if path is None and isinstance(env, dict):
            path = env.get(b"PATH")
    resolved = shutil.which(program, path=os.fsdecode(path) if path is not None else None) or program
    names = [os.path.basename(p).casefold().removesuffix(".exe") for p in (program, os.path.realpath(resolved))]
    if any(_DESKTOP.search(name) for name in names):
        raise PermissionError(_ERROR)
    if any(name in _SHELLS or name.startswith("python") for name in names):
        parts = [argv] if isinstance(argv, (str, bytes)) else argv
        if any(_DESKTOP.search(os.fsdecode(a)) for a in parts):
            raise PermissionError(_ERROR)


def enforce():
    global _INSTALLED
    if any(_SETTING.search(k) for k in os.environ) or any(shutil.which(p) for p in (
            "welink", "welink-cli", "welink_cli", "welinkcli", "local-agent", "databuddy-local-agent")):
        raise RuntimeError(_ERROR)
    if not _INSTALLED:
        sys.addaudithook(_check_launch)
        _INSTALLED = True

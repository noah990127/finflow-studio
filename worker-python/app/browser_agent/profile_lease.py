"""Exclusive ownership and crash recovery for persistent Chromium profiles."""
import errno
import sys
if sys.platform == "win32":
    import msvcrt
else:
    import fcntl
import logging
import os
import socket
from pathlib import Path

from .interaction import BrowserTaskFailure

STARTUP_FAILURE_CODES = frozenset({
    "BROWSER_PROFILE_BUSY", "BROWSER_PROFILE_UNSAFE", "BROWSER_START_TIMEOUT", "BROWSER_START_FAILED",
})
_SINGLETONS = ("SingletonLock", "SingletonSocket", "SingletonCookie")


def _busy():
    return BrowserTaskFailure("BROWSER_PROFILE_BUSY", "浏览器登录环境仍被其他运行占用，本轮未打开目标网页或提交操作；占用结束后可继续执行。")


def _unsafe():
    return BrowserTaskFailure("BROWSER_PROFILE_UNSAFE", "浏览器登录环境的启动锁无法安全恢复，本轮未打开目标网页或提交操作；请联系平台管理员。")


class ProfileLease:
    """Hold an OS lock until browser shutdown; never delete login/profile data.

    Chromium's singleton lock contains hostname-PID. A container replacement
    preserves the profile volume but not that hostname or its local socket.
    Only remove the three singleton symlinks when their owner is proven gone.
    """
    def __init__(self, directory):
        self.directory = Path(directory)
        self.fd = None

    def acquire(self):
        self.directory.mkdir(parents=True, exist_ok=True, mode=0o700)
        try:
            lock = self.directory / ".finflow-profile.lease"
            if lock.is_symlink() or self.directory.is_symlink():
                raise _unsafe()
            self.fd = os.open(lock, os.O_CREAT | os.O_RDWR | getattr(os, "O_NOFOLLOW", 0), 0o600)
            if sys.platform == "win32":
                msvcrt.locking(self.fd, msvcrt.LK_NBLCK, 1)
            else:
                fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            self.release()
            raise (_busy() if exc.errno in (errno.EAGAIN, errno.EACCES) else _unsafe()) from exc
        try:
            if sys.platform != "win32":
                self.recover()
        except BaseException:
            self.release()
            raise

    def recover(self):
        if self.fd is None:
            raise RuntimeError("profile lease not held")
        paths = [self.directory / name for name in _SINGLETONS]
        if any(p.exists() and not p.is_symlink() for p in paths):
            raise _unsafe()
        lock, endpoint, _ = paths
        if not lock.is_symlink():
            # Do not guess ownership if Chromium's ownership evidence is missing.
            if any(p.is_symlink() for p in paths[1:]):
                raise _unsafe()
            return False
        hostname, sep, pid_text = os.readlink(lock).rpartition("-")
        if not sep or not hostname or not pid_text.isdecimal() or int(pid_text) <= 0:
            raise _unsafe()
        if hostname == socket.gethostname():
            try:
                os.kill(int(pid_text), 0)
            except ProcessLookupError:
                pass
            except (PermissionError, OverflowError):
                raise _busy()
            else:
                raise _busy()
        # The socket is local to the owning container. A reachable endpoint
        # always wins over stale-looking PID/hostname information.
        if endpoint.is_symlink():
            target = endpoint.resolve(strict=False)
            if target.exists():
                if hostname != socket.gethostname() or not target.is_socket():
                    raise _busy()
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
                    conn.settimeout(0.2)
                    try:
                        conn.connect(str(target))
                    except OSError as exc:
                        if exc.errno not in (errno.ECONNREFUSED, errno.ENOENT):
                            raise _busy() from exc
                    else:
                        raise _busy()
        for p in paths:
            if p.is_symlink():
                p.unlink()
        logging.getLogger(__name__).info("Recovered stale Chromium singleton lock (profile data retained)")
        return True

    def release(self):
        if self.fd is not None:
            os.close(self.fd)
            self.fd = None

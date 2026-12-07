import os
import socket

import pytest
from app.browser_agent.interaction import BrowserTaskFailure
from app.browser_agent.profile_lease import ProfileLease


def stale_profile(p, owner="previous-container-999999"):
    (p / "SingletonLock").symlink_to(owner)
    (p / "SingletonSocket").symlink_to(p / "nonexistent" / "socket")
    (p / "SingletonCookie").symlink_to("123456")


def test_crash_recovery_preserves_login_data(tmp_path):
    stale_profile(tmp_path)
    cookies = tmp_path / "Cookies"
    cookies.write_bytes(b"synthetic test data")
    lease = ProfileLease(tmp_path)
    try:
        lease.acquire()
        assert not any(p.is_symlink() for p in tmp_path.glob("Singleton*"))
        assert cookies.read_bytes() == b"synthetic test data"
        with pytest.raises(BrowserTaskFailure, match="占用"):
            ProfileLease(tmp_path).acquire()
    finally:
        lease.release()
    other = ProfileLease(tmp_path)
    other.acquire()
    other.release()


def test_live_pid_never_removed(tmp_path):
    stale_profile(tmp_path, f"{socket.gethostname()}-{os.getpid()}")
    with pytest.raises(BrowserTaskFailure) as failure:
        ProfileLease(tmp_path).acquire()
    assert failure.value.code == "BROWSER_PROFILE_BUSY"
    assert (tmp_path / "SingletonLock").is_symlink()


def test_unrecognized_lock_never_removed(tmp_path):
    (tmp_path / "SingletonLock").write_text("unknown")
    with pytest.raises(BrowserTaskFailure) as failure:
        ProfileLease(tmp_path).acquire()
    assert failure.value.code == "BROWSER_PROFILE_UNSAFE"
    assert (tmp_path / "SingletonLock").read_text() == "unknown"


def test_existing_endpoint_from_other_container_never_removed(tmp_path):
    address = tmp_path / "existing-endpoint"
    address.touch()
    (tmp_path / "SingletonLock").symlink_to("other-container-999999")
    (tmp_path / "SingletonSocket").symlink_to(address)
    with pytest.raises(BrowserTaskFailure) as failure:
        ProfileLease(tmp_path).acquire()
    assert failure.value.code == "BROWSER_PROFILE_BUSY"
    assert (tmp_path / "SingletonSocket").is_symlink()
    assert address.exists()

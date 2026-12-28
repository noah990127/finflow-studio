import asyncio
from io import BytesIO
from pathlib import Path
from types import SimpleNamespace

import pytest

from app import browser_desktop
from app.browser_agent import finalization_jobs, service
from app.browser_runner import app as runner


def test_managed_startup_preserves_bundled_browser_and_profile(monkeypatch, tmp_path):
    browser = str(tmp_path / "app" / "chromium" / "chrome.exe")
    monkeypatch.setenv("BROWSER_EXECUTABLE_PATH", browser)
    monkeypatch.setattr(browser_desktop, "workstation", lambda: True)
    monkeypatch.setattr(browser_desktop.os, "umask", lambda _: None)
    monkeypatch.setattr(Path, "home", lambda: tmp_path)
    pipe = SimpleNamespace(isatty=lambda: False, buffer=BytesIO(b'{"owner":"test"}\n'))
    monkeypatch.setattr(browser_desktop.sys, "stdin", pipe)
    started = []

    async def supervised(settings, home):
        started.append((settings["owner"], home, browser_desktop.os.environ["BROWSER_EXECUTABLE_PATH"]))

    monkeypatch.setattr(browser_desktop, "supervised", supervised)
    browser_desktop.managed_main()
    profile = tmp_path / ".databuddy" / "desktop-assistant"
    assert profile.is_dir()
    assert started == [("test", profile, browser)]


@pytest.mark.asyncio
async def test_upgrade_waits_for_requests_human_input_jobs_sessions_and_finalization(monkeypatch):
    idle = browser_desktop.idle_for_update
    requests = set()
    monkeypatch.setattr(browser_desktop, "_inflight", requests)
    monkeypatch.setattr(service.executor, "executions", {})
    monkeypatch.setattr(runner.browsers, "sessions", {})
    monkeypatch.setattr(finalization_jobs, "jobs", {})
    assert idle()
    requests.add(asyncio.current_task())
    assert not idle()
    requests.clear()
    runner.browsers.sessions["manual"] = object()
    assert not idle()
    runner.browsers.sessions.clear()
    status = SimpleNamespace(state=service.TaskState.input_required)
    job = asyncio.get_running_loop().create_future()
    service.executor.executions["task"] = SimpleNamespace(
        task=SimpleNamespace(status=status), job=None)
    assert not idle()
    service.executor.executions["task"].job = job
    status.state = service.TaskState.completed
    assert not idle()
    job.set_result(None)
    assert idle()
    finalization_jobs.jobs["history"] = asyncio.current_task()
    assert not idle()
    finalization_jobs.jobs.clear()
    assert idle()

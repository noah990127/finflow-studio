import asyncio
from types import SimpleNamespace

import pytest

from app import browser_desktop
from app.browser_agent import finalization_jobs, service
from app.browser_runner import app as runner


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

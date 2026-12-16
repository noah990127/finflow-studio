"""Create 1,000 tasks through authenticated HTTP on a disposable local server.

Tests read consistency for two sessions. This does not simulate 1,000 connected users.
"""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import os
import secrets
from time import perf_counter
from urllib.parse import urlparse
from uuid import uuid4

import httpx


def verify():
    origin = os.environ.get("TEAMOPS_URL", "http://127.0.0.1:5174").rstrip("/")
    if urlparse(origin).hostname not in {"localhost", "127.0.0.1", "::1"}:
        raise SystemExit("This check requires a disposable local instance.")
    options = dict(base_url=origin + "/api/", trust_env=False, timeout=45)
    with httpx.Client(**options) as admin, httpx.Client(**options) as worker:
        admin.post("auth/login", json={"username": os.environ["FINFLOW_TEST_USERNAME"],
                                        "password": os.environ["FINFLOW_TEST_PASSWORD"]}).raise_for_status()
        user = "volume-" + uuid4().hex[:12]
        token = admin.post("auth/invitations", json={"username": user, "reset": False}).raise_for_status().json()["token"]
        worker.post("auth/accept-invite", json={"token": token, "password": secrets.token_urlsafe(24)}).raise_for_status()

        def write(route, **payload):
            response = admin.post("teamops/" + route, json=dict(payload, requestId=str(uuid4()), confirmed=True))
            return response.raise_for_status().json()

        prefix = write("tenants", name="容量验收 " + user)["id"] + "/"
        unit = write(prefix + "units", name="数据平台部", kind="DEPARTMENT")["id"]
        write(prefix + "members", username=user, displayName="验收成员", unitId=unit, role="MEMBER")
        project = write(prefix + "projects", unitId=unit, name="容量验收", owner=os.environ["FINFLOW_TEST_USERNAME"],
                        goal="核对分页总数", memberIds=[user], status="ACTIVE")["id"]

        def create(i):
            due = datetime.now(timezone.utc) + timedelta(days=4 + i % 30)
            return write(prefix + "tasks", title=f"开发回归第{i}项", unitId=unit, projectId=project,
                         criteria="提供验收证据", dueAt=due.isoformat(), owner=user)["task"]["id"]

        def read(i):
            start = perf_counter()
            result = (admin if i % 2 else worker).get("teamops/" + prefix + "tasks",
                params={"filter": "OPEN", "size": 10, "page": i + 1}).raise_for_status().json()
            assert result["total"] == result["counts"]["OPEN"] == 1000
            assert len(result["items"]) == 10
            return perf_counter() - start, {t["id"] for t in result["items"]}

        start = perf_counter()
        with ThreadPoolExecutor(4) as pool:
            ids = set(pool.map(create, range(1000)))
        assert len(ids) == 1000
        print(f"1,000 distinct tasks committed in {perf_counter()-start:.2f}s")
        with ThreadPoolExecutor(8) as pool:
            pages = list(pool.map(read, range(100)))
        assert set().union(*(s for _, s in pages)) == ids
        ms = sorted(duration * 1000 for duration, _ in pages)
        print(f"100 pages verified with 8 threads and 2 sessions. p50={ms[49]:.0f}ms p95={ms[94]:.0f}ms")

        # The owner's private AI handoffs must not multiply ordinary tasks or surface on the manager's inbox.
        rows = []
        for page in range(1, 11):
            result = worker.get("teamops/inbox", params={"page": page, "size": 100}).raise_for_status().json()
            assert result["total"] == 1000 and result["counts"]["AI_ATTENTION"] == 0
            rows.extend(item["id"] for item in result["items"])
        assert len(rows) == len(set(rows)) == 1000 and set(rows) == ids
        manager = admin.get("teamops/inbox", params={"filter": "AI_ATTENTION"}).raise_for_status().json()
        assert manager["total"] == 0
        print("1,000 distinct owner inbox tasks, no spurious AI handoffs")


if __name__ == "__main__":
    verify()

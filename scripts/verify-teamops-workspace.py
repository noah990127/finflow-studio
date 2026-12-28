"""End-to-end WeTask HTTP contract checks against the packaged Java service and a disposable database."""
import argparse
import json
from pathlib import Path
import runpy
import secrets
import tempfile

support = runpy.run_path(str(Path(__file__).with_name("verify-teamops-enterprise.py")))
approved, Client = support["approved"], support["Client"]


def verify(port, tenant, project, tokens, passwords):
    admin = Client(port).login("organizer", passwords[0])
    member = Client(port).login("alice", passwords[1])
    base = "/api/teamops/" + tenant
    ui = base + "/wetask-workspace"
    internal = "/internal/teamops/" + tenant
    bridges = {p: Client(port, internal + "/" + p, tokens[p]) for p in support["PROVIDERS"]}
    wt = bridges["wetask"]
    assert admin.call(ui)["sources"][project] == "LEGACY"
    admin.call(internal + "/wetask/workspace/claim", {}, expect=403)
    fields = dict(name="新项目", status="ACTIVE", goal="减少重复录入")
    edit = dict(**fields, owner="organizer", memberIds=["alice"], confirmed=True)
    admin.call(base + "/projects", approved(**fields, owner="organizer"), expect=409)
    command = approved(operation="CREATE", project=edit)
    member.call(ui + "/projects", command, expect=403)
    job = admin.call(ui + "/projects", command)
    assert admin.call(ui + "/projects", command) == job
    member.call(ui + "/jobs/" + job["id"], expect=403)
    assert len(admin.call(base + "/directory")["projects"]) == 1

    def claim(op, actor="E1"):
        job = wt.call("/workspace/claim", {})
        assert job["operation"] == op and not job["verifyOnly"] and job["employeeId"] == actor
        assert wt.call("/workspace/claim", {}) == {}
        return job

    def receipt(job, rev, key="P2", **extra):
        return dict(outcome="SENT", leaseId=job["leaseId"], remoteVersion=rev, verifiedEmployeeId=job["employeeId"],
                    projectKey=key, **extra)

    def send(body):
        assert wt.call("/workspace/receipt", body)["state"] == "SENT"

    create = claim("CREATE")
    assert create["fields"] == fields and create["idempotencyKey"] == job["id"]
    response = receipt(create, 1, project=fields)
    wt.call("/workspace/receipt", dict(response, verifiedEmployeeId="E2"), expect=403)
    send(response)
    state = admin.call(ui + "/jobs/" + job["id"])
    pid = state["target"]
    assert state["state"] == "SENT" and admin.call(ui)["sources"][pid] == "MANAGED"
    assert admin.call(ui + "/projects", command) == state
    edit.update(id=pid, version=1, status="ARCHIVED")
    admin.call(ui + "/projects", approved(operation="DELETE", project=edit, deleteName=edit["name"]), expect=409)
    admin.call(ui + "/projects", approved(operation="UPDATE", project=edit))
    update = claim("UPDATE")
    assert update["expectedVersion"] == 1
    wt.call("/workspace/receipt", receipt(update, 1, project=fields), expect=409)
    send(receipt(update, 2, project=dict(fields, status="ARCHIVED")))
    edit.update(version=2)
    admin.call(ui + "/projects", approved(operation="DELETE", project=edit, deleteName="错误"), expect=409)
    admin.call(ui + "/projects", approved(operation="DELETE", project=edit, deleteName=edit["name"]))
    send(receipt(claim("DELETE"), 3))
    assert admin.call(ui)["sources"][pid] == "REMOVED"
    print("PASS remote confirmation, permissions, replay, optimistic locking, archive and deletion")

    published = support["meeting"](admin, member, base, project, bridges["outlook"], bridges["welink"])
    task = support["assign"](admin, base, project, published)
    dispatch = base + "/connectors/wetask/" + task["id"]
    plan = admin.call(dispatch)
    admin.call(dispatch, approved(version=plan["version"], fingerprint=plan["fingerprint"]))
    initial = wt.call("/claim", {})["job"]
    path = base + "/tasks/" + task["id"]
    def act(who, version, action, **fields):
        return who.call(path + "/actions", approved(version=version, action=action, **fields))["task"]
    started = act(member, task["version"], "CLAIM")
    changed = act(member, started["version"], "PROGRESS", progress=43, note="仅团队可见")
    assert member.call(ui + "/tasks/" + task["id"])["state"] == "WAIT_LINK"
    assert not wt.call("/workspace/claim", {})
    wt.call("/receipt", dict(id=initial["id"], lease=initial["lease"], outcome="SENT", externalId="WT-1"))
    assert admin.call(base + "/tasks")["items"][0]["progress"] == 43
    for client, mine in ((admin, False), (member, True)):
        answer = client.call(base + "/brief", dict(q="查看 WeTask 任务", mine=mine))
        assert answer["filter"] == "WETASK" and answer["sources"][0]["id"] == task["id"]
        assert "43%" in answer["answer"]
        assert client.call(base + "/brief", dict(q="我有哪些 WeTask 项目", mine=mine))["projects"]["personalLookup"]
    assert member.call(ui + "/tasks/" + task["id"])["state"] == "QUEUED"
    for revision, action in enumerate(("CLAIM", "PROGRESS"), start=1):
        job = claim("PROGRESS", "E2")
        assert job["fields"]["action"] == action and job["expectedVersion"] == revision - 1
        assert "仅团队可见" not in str(job)
        send(receipt(job, revision, key="OPS-1", externalId="WT-1"))
    assert admin.call(ui + "/tasks/" + task["id"])["state"] == "SENT"
    event = dict(eventId="r2", externalId="WT-1", employeeId="E2", projectKey="OPS-1",
                 sourceVersion=2, version=changed["version"], action="PROGRESS", progress=54, note="来自 WeTask")
    assert wt.call("/progress", event)["outcome"] == "STALE"
    replay = wt.call("/progress", event)
    assert replay["outcome"] == "DUPLICATE" and replay["sourceVersion"] == 2
    assert wt.call("/links")["items"][0]["sourceVersion"] == 2
    applied = wt.call("/progress", dict(event, eventId="r3", sourceVersion=3))
    assert applied["outcome"] == "APPLIED" and not wt.call("/workspace/claim", {})
    assert member.call("/api/teamops/inbox?filter=OWNED")["items"][0]["progress"] == 54
    submitted = act(member, applied["version"], "SUBMIT", note="复核完成", noEvidenceReason="现场验收")
    act(admin, submitted["version"], "ACCEPT")
    for rev, actor, status in [(4, "E2", "SUBMITTED"), (5, "E1", "ACCEPTED")]:
        job = claim("PROGRESS", actor)
        assert job["fields"]["status"] == status and job["expectedVersion"] == rev - 1
        send(receipt(job, rev, key="OPS-1", externalId="WT-1"))
    assert not wt.call("/workspace/claim", {})
    print("PASS meeting, in-flight assignment, employee progress, receipt ordering, no echo, submission and acceptance")


def verify_browser(args, port, tenant, tokens, password):
    from playwright.sync_api import sync_playwright, expect
    web = runpy.run_path(str(Path(__file__).with_name("verify-teamops-handoff.py")))
    button = web["button"]
    errors = []
    bridge = Client(port, "/internal/teamops/" + tenant + "/wetask", tokens["wetask"])
    with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
        page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                                "organizer", password, 1280, errors)
        page.goto("/#/team?tenant=" + tenant)
        button(page.get_by_role("navigation", name="团队工作台"), "项目").click()
        expect(button(page, "新建 WeTask 项目")).to_be_visible()
        with page.expect_response(lambda r: r.url.endswith("/my-wetask-projects")):
            button(page, "从 WeTask 接入").click()
        read = bridge.call("/projects/claim", {})
        assert read["employeeId"] == "E1"
        bridge.call("/projects/receipt", dict(leaseId=read["leaseId"], state="READY", verifiedEmployeeId="E1",
                                               items=[dict(key="SR-5", name="直接接入的项目")]))
        dialog = page.get_by_role("dialog", name="从 WeTask 接入", exact=True)
        dialog.get_by_role("combobox", name="我的 WeTask 项目").click()
        page.get_by_text("直接接入的项目 · SR-5", exact=True).click()
        web["fits"](page)
        button(dialog, "接入项目").click()
        with page.expect_response(lambda r: r.url.endswith("/wetask-workspace/projects")) as saved:
            button(page, "确认接入项目").click()
        assert saved.value.ok, saved.value.status
        job = bridge.call("/workspace/claim", {})
        assert job["operation"] == "CONNECT" and job["projectKey"] == "SR-5" and not job["fields"]
        record = dict(name="直接接入的项目", goal="复用现有数据", status="ACTIVE")
        def confirm(claim, revision):
            bridge.call("/workspace/receipt", dict(outcome="SENT", verifiedEmployeeId="E1", projectKey="SR-5",
                        remoteVersion=revision, leaseId=claim["leaseId"], project=record))
        confirm(job, 7)
        article = page.locator("article").filter(has_text=record["name"])
        expect(article).to_contain_text(record["goal"], timeout=10000)
        with page.expect_response(lambda r: r.url.endswith("/wetask-workspace/projects")):
            button(article, "刷新 WeTask").click()
        refresh = bridge.call("/workspace/claim", {})
        assert refresh["operation"] == "REFRESH" and refresh["expectedVersion"] == 7
        record["goal"] = "从源项目重新读取"
        confirm(refresh, 8)
        expect(article).to_contain_text(record["goal"], timeout=10000)
        page.set_viewport_size({"width": 360, "height": 840})
        web["fits"](page)
        button(page, "新建 WeTask 项目").click()
        expect(page.get_by_label("项目名称", exact=True)).to_be_visible()
        web["fits"](page)
        assert not errors, errors
        print("PASS desktop and narrow project pages, authenticated import, refresh and create form")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java", default="java")
    p.add_argument("--jar", type=Path, default=support["DEFAULT_JAR"])
    p.add_argument("--chromium")
    p.add_argument("--dist", type=Path, default=Path(__file__).resolve().parents[1] / "frontend/dist")
    args = p.parse_args()
    if not __debug__:
        p.error("Run without -O")
    with tempfile.TemporaryDirectory(prefix="teamops-workspace-") as tmp:
        folder = Path(tmp)
        passwords = [secrets.token_urlsafe(28) for _ in range(2)]
        with support["backend"](args.java, args.jar.resolve(), folder, passwords[0]) as port:
            tenant, project = support["bootstrap"](port, *passwords)
        tokens = {p: secrets.token_hex(32) for p in support["PROVIDERS"]}
        policy = support["write_policy"](folder, tenant, project, tokens)
        config = json.loads(policy.read_text())
        config["tenants"][tenant]["wetaskWorkspace"] = True
        policy.write_text(json.dumps(config))
        with support["backend"](args.java, args.jar.resolve(), folder, passwords[0], policy) as port:
            verify(port, tenant, project, tokens, passwords)
            if args.chromium:
                verify_browser(args, port, tenant, tokens, passwords[0])


if __name__ == "__main__":
    main()

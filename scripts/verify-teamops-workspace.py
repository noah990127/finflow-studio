"""End-to-end WeTask HTTP contract checks against the packaged Java service and a disposable database."""
import argparse
from datetime import UTC, datetime, timedelta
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
    detach = approved(projectId=pid, version=1, name=fields["name"])
    member.call(ui + "/detach", detach, expect=403)
    admin.call(ui + "/detach", detach, expect=409)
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
    assert plan["state"] == "QUEUED" and not plan["canSend"]
    assert member.call(ui + "/tasks/" + task["id"])["state"] == "CREATING"
    path = base + "/tasks/" + task["id"]
    def act(who, version, action, **fields):
        return who.call(path + "/actions", approved(version=version, action=action, **fields))["task"]
    started = act(member, task["version"], "CLAIM")
    changed = act(member, started["version"], "PROGRESS", progress=43, note="仅团队可见")
    assert member.call(ui + "/tasks/" + task["id"])["state"] == "WAIT_LINK"
    assert not wt.call("/workspace/claim", {})
    # Work may start before the creation worker has even picked up the assignment.
    initial = wt.call("/claim", {})["job"]
    assert initial["actorEmployeeId"] == "E1"
    assert initial["objectId"] == task["id"] and initial["payload"]["ownerEmployeeId"] == "E2"
    assert not wt.call("/claim", {})["job"]
    wt.call("/receipt", dict(id=initial["id"], lease=initial["lease"], outcome="SENT", externalId="WT-1"))
    assert admin.call(base + "/tasks")["items"][0]["progress"] == 43
    verify_inbox(member, admin, base, wt, task)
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

    # Pre-authorized host directives go through the same queue even if the team completes work offline.
    support["host_directives"](admin, member, base, project, bridges["welink"])
    auto = wt.call("/claim", {})["job"]
    assert auto["payload"]["projectKey"] == "OPS-1" and auto["payload"]["ownerEmployeeId"] == "E2"
    assert "请陈静跟进这个事" not in json.dumps(auto, ensure_ascii=False)
    assert not wt.call("/claim", {})["job"]
    wt.call("/receipt", dict(id=auto["id"], lease=auto["lease"], outcome="SENT", externalId="WT-2"))
    for rev, actor, action in [(1, "E2", "CLAIM"), (2, "E2", "PROGRESS"), (3, "E2", "SUBMIT"), (4, "E1", "ACCEPT")]:
        item = claim("PROGRESS", actor)
        assert item["fields"]["action"] == action
        send(receipt(item, rev, key="OPS-1", externalId="WT-2"))

    fields = dict(title="领导直接交办", criteria="核实项目进度", priority="P2", projectId=project, owner="alice",
                  reviewer="organizer", dueAt=(datetime.now(UTC) + timedelta(days=3)).isoformat())
    admin.call(base + "/tasks", dict(approved(**fields), confirmed=False))
    assert not wt.call("/claim", {})["job"]
    command = approved(**fields)
    formal = admin.call(base + "/tasks", command)["task"]
    assert admin.call(base + "/tasks", command)["task"]["id"] == formal["id"]
    direct = wt.call("/claim", {})["job"]
    assert direct["objectId"] == formal["id"] and direct["payload"]["title"] == fields["title"]
    assert not wt.call("/claim", {})["job"]
    wt.call("/receipt", dict(id=direct["id"], lease=direct["lease"], outcome="UNCERTAIN"))
    assert not wt.call("/claim", {})["job"]
    assert member.call(ui + "/tasks/" + formal["id"])["state"] == "CREATE_UNCERTAIN"
    assert wt.call("/uncertain")["items"][0]["idempotencyKey"] == direct["idempotencyKey"]
    wt.call("/reconcile", dict(id=direct["id"], lease=direct["lease"], outcome="SENT", externalId="WT-3"))
    print("PASS automatic meeting and leader dispatch, draft exclusion, completed-before-claim, uncertain reconciliation")


def verify_inbox(member, admin, base, wt, task):
    path = "/api/teamops/my-wetask-inbox"
    member.call(path, {"employeeId":"E1"}, expect=400)
    member.call(path, {"size":101}, expect=400)
    member.call(path, dict(tenantId="no-such-team"), expect=403)
    member.call(path, dict(tenantId=123), expect=400)
    assert member.call(path, dict(tenantId=base.split("/")[-1]))["sources"][0]["state"] == "CHECKING"
    assert member.call(path, {"refresh":True})["total"] == 0
    job = wt.call("/todos/claim", {})
    assert job["employeeId"] == "E2" and wt.call("/todos/claim", {}) == {}
    def row(project, key, title):
        return dict(projectKey=project, projectName="外部项目", externalId=key, employeeId="E2",
                    status="处理中", title=title, progress=15, version=7, actions=["PROGRESS","SUBMIT"], dueAt="2027-01-01T10:00:00+08:00")
    batch = dict(leaseId=job["leaseId"], verifiedEmployeeId="E2", page=1, state="PAGE",
                 items=[row("OPS-1", "WT-1", task["title"]), row("OTHER", "WT-1", "本人的独立工作")])
    wt.call("/todos/receipt", dict(batch, page=2), expect=400)
    assert wt.call("/todos/receipt", batch)["accepted"]
    assert member.call(path,{})["total"] == 0
    more = [row("OTHER", "WT-" + str(i), "其他项目 " + str(i)) for i in range(2,46)]
    assert wt.call("/todos/receipt", dict(batch, state="READY", page=2, items=more))["accepted"]
    wt.call("/todos/receipt", batch, expect=403)
    records = [member.call(path, dict(page=i, size=20)) for i in (1,2,3)]
    assert all(p["total"]==45 and p["sources"][0]["state"]=="READY" for p in records)
    rows = [t for page in records for t in page["items"]]
    assert len(rows)==len({r["externalId"] for r in rows})==45 and all(r["projectKey"]=="OTHER" for r in rows)
    assert all("employeeId" not in r and "leaseId" not in r for r in rows)
    assert admin.call(path,{})["total"] == 0 and admin.call(base + "/tasks")["total"] == 1
    wrong = wt.call("/todos/claim", {})
    assert wrong["employeeId"] == "E1"
    wt.call("/todos/receipt", dict(batch, state="READY", leaseId=wrong["leaseId"], verifiedEmployeeId="E1"))
    rejected = admin.call(path,{})
    assert rejected["sources"][0]["state"] == "MISMATCH" and rejected["total"]==0
    assert member.call(path,{})["total"] == 45
    print("PASS private, atomic, paginated employee inbox, exact link deduplication, cross-user rejection")


def verify_browser(args, port, tenant, tokens, passwords):
    from playwright.sync_api import sync_playwright, expect
    web = runpy.run_path(str(Path(__file__).with_name("verify-teamops-handoff.py")))
    button = web["button"]
    errors = []
    bridge = Client(port, "/internal/teamops/" + tenant + "/wetask", tokens["wetask"])
    with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
        employee = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                                    "alice", passwords[1], 1280, errors)
        with employee.expect_response(lambda r: r.url.endswith("/my-wetask-inbox")) as loaded:
            employee.goto("/#/")
        assert loaded.value.ok and loaded.value.json()["enabled"]
        button(employee.locator(".project-manager-toolbar"), "我的待办").click()
        mine = employee.get_by_role("dialog", name="我的待办", exact=True)
        feed = mine.get_by_role("region", name="WeTask 待办", exact=True)
        item = button(feed, "本人的独立工作")
        expect(item).to_be_visible()
        web["fits"](employee)
        employee.set_viewport_size({"width": 360, "height": 840})
        expect(mine.locator(".inbox > header")).to_contain_text("团队任务 ")
        more = button(feed, "查看全部 WeTask 待办")
        if more.is_visible():
            more.click()
        button(feed, "下一页").press("Enter")
        expect(feed).to_contain_text("2 / 3")
        expect(item).not_to_be_visible()
        web["fits"](employee)
        button(feed, "上一页").click()
        item.press("Enter")
        detail = employee.get_by_role("dialog", name="WeTask 工单", exact=True)
        link = detail.get_by_role("link", name="查看原单")
        expect(link).to_have_attribute("href", "https://tasks.corp.example/issues/WT-1")
        expect(link).to_have_attribute("rel", "noopener noreferrer")
        expect(button(detail, "委派 AI 成员")).to_be_visible()
        button(detail, "更新进度").click()
        detail.get_by_label("进度百分比").fill("62")
        detail.get_by_label("进展说明").fill("完成数据核对")
        web["fits"](employee)
        with employee.expect_response(lambda r: r.url.endswith("/my-wetask-inbox/actions")) as wrote:
            button(detail, "同步进度").click()
        assert wrote.value.ok, wrote.value.status
        act = bridge.call("/todos/actions/claim", {})
        assert act["progress"] == 62 and act["note"] == "完成数据核对"
        assert act["projectKey"] == "OTHER" and act["externalId"] == "WT-1" and act["employeeId"] == "E2"
        bridge.call("/todos/actions/receipt", dict(leaseId=act["leaseId"], outcome="SENT", verifiedEmployeeId="E2",
                                                   projectKey="OTHER", externalId="WT-1", remoteVersion=8))
        read = bridge.call("/todos/claim", {})
        assert read["employeeId"] == "E2"
        current = dict(employeeId="E2", projectKey="OTHER", externalId="WT-1", title="本人的独立工作",
                       progress=62, version=8, status="处理中", actions=["PROGRESS","SUBMIT"])
        bridge.call("/todos/receipt", dict(leaseId=read["leaseId"], state="READY", page=1, verifiedEmployeeId="E2",
                                           items=[current]+[dict(current,externalId=f"WT-{i}",title=f"工作 {i}") for i in range(2,45)]))
        stamp = datetime.now(UTC)
        expect(detail).to_contain_text("62%",timeout=12000)
        expect(detail).to_contain_text("已同步到 WeTask")
        button(detail, "提交成果").click()
        detail.get_by_label("成果说明").fill("已核对")
        web["fits"](employee)
        employee.keyboard.press("Escape")
        expect(detail).not_to_be_visible()
        button(feed, "下一页").click()
        expect(feed).to_contain_text("2 / 3")
        # Once the short refresh coalescing window passes, a revoked grant must remove the
        # previous snapshot, including after navigating away from page one.
        wait = 5100 - int((datetime.now(UTC) - stamp).total_seconds() * 1000)
        if wait > 0:
            employee.wait_for_timeout(min(wait, 5200))
        with employee.expect_response(lambda r: r.url.endswith("/my-wetask-inbox")
                                       and r.request.post_data_json.get("refresh")) as refreshed:
            button(feed, "刷新 WeTask").click()
        assert refreshed.value.json()["sources"][0]["state"] == "CHECKING"
        request = bridge.call("/todos/claim", {})
        assert request["employeeId"] == "E2"
        bridge.call("/todos/receipt", dict(leaseId=request["leaseId"], page=1, state="LOGIN_REQUIRED", items=[]))
        expect(feed).to_contain_text("请重新登录本人 WeTask 账号", timeout=10000)
        expect(feed.locator("article")).to_have_count(0)
        employee.context.close()
        print("PASS private WeTask progress and receipt refresh in place, secure link, 360px pagination and revocation")

        page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                                "organizer", passwords[0], 1280, errors)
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
        article.locator("summary").filter(has_text="项目详情").click()
        button(article, "仅解除工作台关联").click()
        page.locator(".el-message-box input").fill(record["name"])
        with page.expect_response(lambda r: r.url.endswith("/wetask-workspace/detach")) as detached:
            button(page, "确认解除关联").click()
        assert detached.value.ok and detached.value.json()["state"] == "DETACHED"
        expect(article).to_contain_text("已解除关联", timeout=10000)
        assert bridge.call("/workspace/claim", {}) == {}
        expect(button(article, "删除 WeTask 项目")).to_have_count(0)
        with page.expect_response(lambda r: r.url.endswith("/my-wetask-projects")) as projects:
            button(article, "重新接入原项目").click()
        if projects.value.json()["state"] == "CHECKING":
            read = bridge.call("/projects/claim", {})
            bridge.call("/projects/receipt", dict(leaseId=read["leaseId"], state="READY", verifiedEmployeeId="E1",
                                                    items=[dict(key="SR-5", name=record["name"])]))
        dialog.get_by_role("combobox", name="我的 WeTask 项目").click()
        page.get_by_text("直接接入的项目 · SR-5", exact=True).click()
        button(dialog, "接入项目").click()
        with page.expect_response(lambda r: r.url.endswith("/wetask-workspace/projects")) as saved:
            button(page, "确认接入项目").click()
        assert saved.value.ok
        reconnect = bridge.call("/workspace/claim", {})
        assert reconnect["operation"] == "CONNECT" and reconnect["projectKey"] == "SR-5"
        confirm(reconnect, 8)
        expect(button(article, "刷新 WeTask")).to_be_visible(timeout=15000)
        expect(article).to_have_count(1)
        print("PASS local disconnect without upstream write, original project reconnect and history")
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
        config["tenants"][tenant].update(wetaskWorkspace=True, wetaskTaskBaseUrl="https://tasks.corp.example/issues/")
        policy.write_text(json.dumps(config))
        with support["backend"](args.java, args.jar.resolve(), folder, passwords[0], policy) as port:
            verify(port, tenant, project, tokens, passwords)
            if args.chromium:
                verify_browser(args, port, tenant, tokens, passwords)


if __name__ == "__main__":
    main()

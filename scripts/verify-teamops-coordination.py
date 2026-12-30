"""Exercise real dependency coordination on a disposable JAR and two local accounts.

No enterprise requests, model credentials or test doubles. Requires Playwright and Chromium.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

suite = runpy.run_path(str(Path(__file__).resolve().with_name("verify-teamops-workload.py")))
helper, web, button, approved = (suite[name] for name in ("helper","web","button","approved"))


def verify(browser, port, passwords, args):
    tenant, project = helper["bootstrap"](port, *passwords, auth_timeout=150)
    admin = helper["Client"](port, auth_timeout=150).login("organizer", passwords[0])
    staff = helper["Client"](port, auth_timeout=150).login("alice", passwords[1])
    api = "/api/teamops/" + tenant

    def make(title, hours, dependency=None):
        return admin.call(api+"/tasks", approved(title=title, projectId=project, owner="alice",
            reviewer="organizer", criteria="原始订单核对无误",
            dependencyIds=[dependency] if dependency else [],
            dueAt=(datetime.now(UTC)+timedelta(hours=hours)).isoformat()))["task"]

    upstream = make("复核采购账单与明细表", 72)
    path = api+"/tasks/"+upstream["id"]
    active = staff.call(path+"/actions", approved(action="CLAIM", version=upstream["version"]))["task"]
    first = make("区域财务月报汇总与复核", 20, upstream["id"])
    make("项目月报结算", 24, upstream["id"])
    make("下月例行抽检", 550, upstream["id"])
    assert staff.call(api+"/today")["blockers"] == {"total":0,"items":[]}
    errors = []
    lead = web["workbench"](browser,f"http://127.0.0.1:{port}",args.dist.resolve(),
                            "organizer",passwords[0],1320,errors)
    lead.set_default_timeout(45000)
    lead.goto("/#/team?tenant="+tenant)
    panel = lead.locator("details.dependency-risks")
    heading = panel.locator("summary")
    expect(heading).to_contain_text("影响 2 项")
    heading.focus()
    heading.press("Enter")
    expect(panel).to_contain_text(first["title"])
    expect(panel).not_to_contain_text("下月例行抽检")
    for width in (1320,360):
        lead.set_viewport_size({"width":width,"height":840})
        web["fits"](lead)
        assert panel.evaluate("el=>el.scrollWidth<=el.clientWidth+1")
        if args.screenshots:
            panel.screenshot(path=args.screenshots/f"coordination-{width}.png",animations="disabled")
    with lead.expect_response(lambda r:r.request.method=="POST" and r.url.endswith("/canvases/personal-copy")) as made:
        button(panel,"编辑副本").click()
    assert made.value.ok, made.value.status
    canvas=lead.get_by_role("dialog",name="成果画布",exact=True)
    text=canvas.get_by_label("Markdown 原文",exact=True)
    expect(text).to_have_value(made.value.request.post_data_json["content"])
    assert all(key in text.input_value() for key in (upstream["id"],first["id"],"建议下一步"))
    resource=made.value.json()["resourceId"]
    with browser.new_context(base_url=f"http://127.0.0.1:{port}") as other:
        denied=other.request.get("/api/native-documents/deliverables/"+resource,headers=staff.headers)
        assert denied.status in (400,403,404), denied.status
    button(canvas,"关闭画布").click()
    expect(canvas).not_to_be_visible()
    print("PASS scoped source counts, mobile keyboard access, editable private brief with both task links",flush=True)

    button(panel,"准备催办").click()
    detail=lead.get_by_role("dialog",name="任务详情",exact=True)
    draft=detail.get_by_label("催办说明",exact=True)
    expect(draft).to_be_visible()
    assert "预计可验收时间" in draft.input_value() and first["title"] not in draft.input_value()
    assert admin.call(path)["task"]["version"]==active["version"]
    button(detail,"确认催办").click()
    expect(detail).to_contain_text("尚未确认已读")
    now=staff.call(path)
    assert sum(change["action"]=="REMIND" for change in now["history"])==1
    suite["close"](lead,detail)
    done=staff.call(path+"/actions",approved(action="SUBMIT",version=now["task"]["version"],
        noEvidenceReason="原件已现场交付",note="按清单核对完成"))["task"]
    expect(panel).to_contain_text("等验收")
    expect(button(panel,"准备催办")).to_have_count(0)
    expect(button(panel,"核对成果")).to_be_visible()
    admin.call(path+"/actions",approved(action="ACCEPT",version=done["version"]))
    expect(panel).not_to_be_visible()
    assert admin.call(api+"/today")["blockers"]["total"]==0 and not errors,errors
    print("PASS no writes on opening, explicit reminder, recipient activity, live transition to review and release")


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java",default="java")
    parser.add_argument("--jar",type=Path,default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist",type=Path,default=Path(__file__).resolve().parents[1]/"frontend/dist")
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots",type=Path)
    args=parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist/"index.html").is_file():
        parser.error("Build Java and Web first and run without -O")
    if args.screenshots:
        args.screenshots.mkdir(parents=True,exist_ok=True)
    expect.set_options(timeout=45000)
    secrets_for_test=[secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-coordination-") as tmp:
        with helper["backend"](args.java,args.jar.resolve(),Path(tmp),secrets_for_test[0]) as port,sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser,port,secrets_for_test,args)


if __name__=="__main__":
    main()

"""Run two-team enrollment against a real local Java server and production Vue build."""
import argparse
import json
from pathlib import Path
import runpy
import secrets
import tempfile
from playwright.sync_api import sync_playwright, expect

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper, button = web["helpers"], web["button"]
Client, approved = helper["Client"], helper["approved"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    password, employee = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
    with tempfile.TemporaryDirectory(prefix="teamops-employees-") as tmp:
        work = Path(tmp).resolve()
        with web["backend"](args.java, args.jar.resolve(), work, password) as port:
            admin = Client(port).login("organizer", password)
            teams = [admin.call("/api/teamops/tenants", approved(name=name))["id"] for name in ("研发团队", "产品团队")]
            ticket = admin.call("/api/auth/invitations", dict(username="employee", reset=False))
            Client(port).call("/api/auth/accept-invite", dict(token=ticket["token"], password=employee))
        policy = work / "access.json"
        policy.write_text(json.dumps({"tenants": {team: {"wetaskToken": secrets.token_hex(40),
            "people": {"employee": {"employeeId": "00071"}}} for team in teams}}))
        with web["backend"](args.java, args.jar.resolve(), work, password, policy) as port, sync_playwright() as pw:
            origin, errors = f"http://127.0.0.1:{port}", []
            staff = Client(port).login("employee", employee)
            assert not staff.call("/api/teamops/tenants")
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                lead = web["workbench"](browser, origin, args.dist.resolve(), "organizer", password, 1280, errors)
                inbox = web["workbench"](browser, origin, args.dist.resolve(), "employee", employee, 1280, errors)
                inbox.goto("/#/team")
                expect(inbox.get_by_text("尚未加入组织", exact=True)).to_be_visible()
                for index, team in enumerate(teams):
                    lead.set_viewport_size(dict(width=1280 if not index else 360, height=800))
                    lead.goto("/#/team?tenant="+team)
                    prompt = lead.get_by_label("查询团队进展", exact=True)
                    prompt.fill("把工号00071加到这个团队")
                    prompt.press("Enter")
                    dialog = lead.get_by_role("dialog", name="按工号添加", exact=True)
                    expect(dialog.get_by_label("员工工号")).to_have_value("00071")
                    button(dialog, "核对工号").click()
                    expect(dialog).to_contain_text("employee")
                    assert len(staff.call("/api/teamops/tenants")) == index
                    assert dialog.evaluate("el=>el.scrollWidth<=el.clientWidth+1")
                    button(dialog, "确认加入 1 人").click()
                    expect(dialog).not_to_be_visible()
                    assert {t["id"] for t in staff.call("/api/teamops/tenants")} == set(teams[:index+1])
                    inbox.bring_to_front()
                    with inbox.expect_response(lambda r: r.url.endswith("/tenants")):
                        inbox.evaluate("window.dispatchEvent(new Event('focus'))")
                    picker=button(inbox, "切换组织")
                    expect(picker).to_contain_text("研发团队")
                    if index:
                        picker.click()
                        inbox.get_by_role("menuitem").filter(has_text="产品团队").click()
                        expect(picker).to_contain_text("产品团队")
                    lead.bring_to_front()
                    base = "/api/teamops/"+team
                    assert staff.call(base+"/directory")["tenant"]["role"] == "MEMBER"
                    staff.call(base+"/members/batch/employees/preview",dict(employeeIds=["00071"]),403)
                print("PASS explicit employee preview, two teams, leading zeroes, member cannot enroll others",flush=True)
                admin = Client(port).login("organizer", password)
                base = "/api/teamops/"+teams[0]
                admin.call(base+"/members",approved(username="employee",displayName="employee",role="MEMBER",unitId="",enabled=False,version=1))
                staff.call(base+"/brief",dict(q="看一下我现在有哪些会议"),403)
                staff.call(base+"/directory",None,403)
                assert [t["id"] for t in staff.call("/api/teamops/tenants")] == teams[1:]
                assert not errors,errors
                print("PASS removal blocks old links and queries without affecting the second team")


if __name__ == "__main__":
    main()

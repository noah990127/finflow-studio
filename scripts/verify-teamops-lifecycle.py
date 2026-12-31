"""Two real browser sessions, the running Java API and its database. Creates isolated local test records."""
import os
import secrets
import uuid
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright


def run():
    origin = os.environ.get("TEAMOPS_URL", "http://127.0.0.1:5174").rstrip("/")
    if urlparse(origin).hostname not in ("localhost", "127.0.0.1", "::1"):
        raise SystemExit("Run only against a disposable local instance")
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(executable_path=os.environ.get("STUDIO_TEST_CHROMIUM"))
        lead = browser.new_context(base_url=origin, locale="zh-CN", timezone_id="Asia/Shanghai")
        member = browser.new_context(base_url=origin, locale="zh-CN", timezone_id="Asia/Shanghai",
                                     viewport={"width": 390, "height": 844})

        def post(session, url, **data):
            response = session.request.post("/api/" + url, data=data)
            assert response.ok, (url, response.status, response.text()[:250])
            return response.json()

        username = "ops" + uuid.uuid4().hex[:10]
        post(lead, "auth/login", username=os.environ["FINFLOW_TEST_USERNAME"],
             password=os.environ["FINFLOW_TEST_PASSWORD"])
        invite = post(lead, "auth/invitations", username=username, reset=False)
        post(member, "auth/accept-invite", token=invite["token"], password=secrets.token_urlsafe(20))
        tenant = post(lead, "teamops/tenants", name="验收组 " + username, confirmed=True,
                      requestId=str(uuid.uuid4()))["id"]
        prefix = f"teamops/{tenant}/"
        post(lead, prefix + "members", username=username, role="MEMBER", displayName="夏林", unitId="",
             position="工程师", skills=["报表"], confirmed=True, version=0, requestId=str(uuid.uuid4()))

        manager, employee = lead.new_page(), member.new_page()
        errors = []
        for page in (manager, employee):
            page.on("pageerror", lambda e: errors.append(str(e)))
            page.set_default_timeout(15000)
            page.goto(f"/#/team?tenant={tenant}", wait_until="domcontentloaded")
        box = ".tf-drawer:visible"
        def click(page, name):
            page.get_by_role("button", name=name, exact=True).click()

        try:
            expect(employee.get_by_role("heading", level=1)).to_have_text("团队任务", timeout=30000)
            expect(employee.locator("section.today, section.workload")).to_have_count(0)
            click(manager, "新建任务")
            manager.locator(box + " textarea").first.fill("请夏林明天下午3点前交付报表，验收标准：数据已复核。")
            click(manager, "整理为任务")
            expect(manager.get_by_label("截止时间", exact=True)).not_to_have_value("")
            expect(manager.get_by_label("验收标准", exact=True)).to_have_value("数据已复核")
            click(manager, "核对并派发")
            click(manager, "确认派发")
            row = employee.locator("button.task").filter(has_text="交付报表")
            expect(row).to_be_visible(timeout=12000)
            row.click()
            click(employee, "认领任务")
            click(employee, "更新进展")
            employee.get_by_label("进展说明", exact=True).fill("报表已完成 65%，等待核对")
            expect(employee.locator(box + " input[type=number]")).to_have_value("65")
            click(employee, "确认更新进展")
            expect(manager.locator(box)).to_contain_text("等待核对", timeout=12000)
            click(employee, "提交验收")
            employee.get_by_label("提交说明", exact=True).fill("已复核源数据，请检查交付物")
            employee.get_by_label("成果链接", exact=True).fill("https://example.org/reports/approved")
            click(employee, "确认提交验收")
            expect(manager.locator(box + " a").filter(has_text="查看本次交付物")).to_have_attribute(
                "href", "https://example.org/reports/approved", timeout=12000)
            before = lead.request.get("/api/" + prefix + "tasks?filter=SUBMITTED").json()
            assert before["total"] == 1 and before["counts"]["ACCEPTED"] == 0
            click(manager, "验收通过")
            click(manager, "确认验收通过")
            expect(employee.locator(box)).to_contain_text("已验收", timeout=12000)
            for page in (manager, employee):
                assert page.evaluate("document.documentElement.scrollWidth <= innerWidth + 1")
            item = lead.request.get("/api/" + prefix + "tasks?filter=ACCEPTED").json()
            assert item["total"] == 1 and item["counts"]["OPEN"] == 0
            assert not errors, errors
            print("PASS: input, assignment, claim, live progress, submission, evidence, acceptance, mobile")
        except Exception:
            for page in (manager, employee):
                print(page.locator("body").inner_text()[-1300:])
            print("Browser errors", errors)
            raise
        finally:
            browser.close()


if __name__ == "__main__":
    run()

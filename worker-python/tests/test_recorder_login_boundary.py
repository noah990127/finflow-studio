import asyncio
from types import SimpleNamespace

import pytest
from app.manual_recorder.login_prepare import business_route, confirmed_entry, login_route, prepared_entry, ready_business_page
from app.manual_recorder.program import import_codegen


def recorded(*urls):
    source = "def run(playwright):\n" + "".join(f"    page.goto({url!r})\n" for url in urls)
    return import_codegen(source,urls[0],"synthetic")


@pytest.mark.parametrize("url",["https://example.test/?cancel_login=1&from=web",
                                "https://example.test/auth/login", "https://example.test/#/signin",
                                "https://example.test/logout/"])
def test_login_without_password_field_is_not_ready(url):
    assert login_route(url)
    page=SimpleNamespace(url=url,is_closed=lambda:False,frames=[])
    with pytest.raises(ValueError, match="登录"):
        asyncio.run(ready_business_page(page,url))


def test_same_route_fresh_session_and_real_business_ids():
    transit="https://wx.mail.qq.com/?cancel_login=1"
    mailbox="https://wx.mail.qq.com/home/index?sid=expired#/list/1"
    program=recorded(transit,mailbox)
    assert prepared_entry(program)==("https://wx.mail.qq.com/home/index#/list/1",2)
    page=SimpleNamespace(url=mailbox.replace("expired","fresh"),is_closed=lambda:False,frames=[])
    assert asyncio.run(confirmed_entry(page,program))==2
    page.url=page.url.replace("/list/1","/compose?mailid=other")
    with pytest.raises(ValueError,match="起点不同"):
        asyncio.run(confirmed_entry(page,program))
    ordinary="https://example.test/order?sid=42&line=1&line=2#/edit?draft=x"
    assert business_route(ordinary)==ordinary
    assert business_route(mailbox.replace("sid=expired","order=1&sid=old&order=2")).endswith("?order=1&order=2#/list/1")


def test_never_skip_to_a_later_page_across_a_user_action():
    url="https://example.test/login"
    source=f"def run(playwright):\n    page.goto({url!r})\n    page.locator('#ok').click()\n    page.goto('https://example.test/work')\n"
    with pytest.raises(ValueError,match="起点"):
        prepared_entry(import_codegen(source,url,"synthetic"))


def test_new_entry_preserves_meeting_identity_without_modifying_recording():
    from app.manual_recorder.login_prepare import prepared_entry
    old="https://meet.example.com/detail?id=one"
    new="https://meet.example.com/detail?id=two#/transcript"
    program={"entry":old,"steps":[{"action":"goto","args":[old]},{"action":"click"}]}
    assert prepared_entry(program,new)==(new,1)
    assert prepared_entry(program)==(old,1)
    for bad in ("https://other.example.com/detail","https://meet.example.com/login"):
        with pytest.raises(ValueError):prepared_entry(program,bad)
    with pytest.raises(ValueError):prepared_entry(dict(program,submitStep="send"),new)
    with pytest.raises(ValueError):prepared_entry(dict(program,steps=program["steps"]+program["steps"][:1]),new)

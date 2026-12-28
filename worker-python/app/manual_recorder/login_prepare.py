"""Separate login navigation from the first business page of a demonstration."""
from urllib.parse import parse_qsl, urlsplit, urlunsplit, unquote_plus

from .program import canonical_url, origin


def login_route(url):
    parts = urlsplit(url)
    for path in (parts.path, parts.fragment.partition("?")[0]):
        if path.rstrip("/").rsplit("/", 1)[-1].lower() in {
            "login", "signin", "sign-in", "logout", "signout", "sign-out"
        }:
            return True
    return any(key.lower() in {"cancel_login", "logout", "signout"}
               for query in (parts.query, parts.fragment.partition("?")[2])
               for key, _ in parse_qsl(query, keep_blank_values=True))


def business_route(url):
    """Preserve business IDs and hash routes. sid is not a session ID on every site."""
    parts = urlsplit(canonical_url(url))
    if parts.hostname == "wx.mail.qq.com":
        # This provider binds sid to one login. Never reopen a prior session.
        query = "&".join(pair for pair in parts.query.split("&")
                         if unquote_plus(pair.partition("=")[0]).lower() != "sid")
        parts = parts._replace(query=query)
    return urlunsplit(parts)


def prepared_entry(program, entry_override=None):
    # Old recordings may start with an authentication redirect followed by
    # a business navigation. Never skip an interaction or a manual checkpoint.
    for index, step in enumerate(program["steps"]):
        if step["action"] != "goto" or step.get("manualAfter"):
            break
        url = step["args"][0]
        if origin(url) != origin(program["entry"]):
            raise ValueError("业务入口超出原网站范围")
        if not login_route(url):
            if entry_override is not None:
                if (program.get("submitStep") or origin(entry_override) != origin(program["entry"])
                        or login_route(entry_override) or any(s["action"] == "goto" for s in program["steps"][index+1:])):
                    raise ValueError("新链接仅可用于同一网站、单一入口的下载操作，请重新示范")
                url = entry_override
            return business_route(url), index + 1
    raise ValueError("示范缺少登录后的业务起点。请在登录完成并打开业务页后再开始示范。")


async def ready_business_page(page,entry):
    """Do not infer authentication success; user explicitly confirms readiness."""
    if page.is_closed():raise ValueError("业务浏览器已关闭，请重新打开")
    try:url=canonical_url(page.url)
    except ValueError:raise ValueError("请完成登录并返回正常业务页面") from None
    if origin(url)!=origin(entry):raise ValueError("请完成登录后返回原业务网站")
    if login_route(url):
        raise ValueError("还在登录或跳转中。请等网站显示登录后的业务页面，再点击继续。")
    for frame in page.frames:
        try:
            loc=frame.locator('input[type=password], input[autocomplete="one-time-code"]').filter(visible=True)
            if await loc.count():raise ValueError("登录页面仍在，请先完成登录")
        except ValueError:raise
        except Exception:
            if frame == page.main_frame:
                raise ValueError("网页正在跳转，请等页面稳定后再继续。") from None
    if page.url != url and canonical_url(page.url) != url:
        raise ValueError("网页正在跳转，请等页面稳定后再继续。")
    return url


async def confirmed_entry(page, program, entry_override=None):
    expected, count = prepared_entry(program, entry_override)
    current = await ready_business_page(page, program["entry"])
    if business_route(current) != expected:
        raise ValueError("当前页面与示范起点不同。请在这个窗口打开示范开始时的业务页面，再点继续。")
    return count

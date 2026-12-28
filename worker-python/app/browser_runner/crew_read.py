"""One approved HTTPS page on an employee's unified, visible desktop. No server endpoint."""
import asyncio
import ipaddress
import os
import re
import socket
import time
from contextlib import suppress, asynccontextmanager, AsyncExitStack
from urllib.parse import urlsplit

from .engine import origin, sites

_HOST = re.compile(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]")
_UNSAFE = re.compile(r"(?i)(?:^|/)(?:logout|signout|auth|token|callback|password|confirm|submit|approve|delete|remove|revoke)(?:/|\.|$)")
_SECRET = re.compile(r"(?i)密码|验证码|密钥|口令|cookie|authorization|password|bearer\s|secret|(?:access|refresh|id)[_ -]?token|api[_ -]?key|-----BEGIN |https?://\S+[?#]")
_BUSY = asyncio.Lock()


def validate(body, desktop):
    if not isinstance(body, dict) or set(body) != {"device", "owner", "tenant", "url", "sessions"}:
        raise ValueError()
    if any(not isinstance(body[k], str) or not body[k] or body[k] != desktop.get(k)
           for k in ("owner", "device", "tenant")):
        raise ValueError()
    allowed = body["sessions"]
    if not isinstance(allowed, list) or len(allowed) > 16 or any(
            not isinstance(s, str) or not re.fullmatch("[a-zA-Z0-9_-]{1,128}", s) for s in allowed):
        raise ValueError()
    url = body["url"]
    if not isinstance(url, str) or len(url) > 1024 or not url.isascii():
        raise ValueError()
    parts = urlsplit(url)
    host, path, port = parts.hostname or "", parts.path, parts.port
    if (not _HOST.fullmatch(host) or len(host) > 253 or port == 0 or not re.fullmatch(r"/[a-zA-Z0-9_./~-]*", path)
            or "//" in path or {".", ".."}.intersection(path.split("/")) or _UNSAFE.search(path)
            or url != "https://" + host + (f":{port}" if port and port != 443 else "") + path):
        raise ValueError()
    return parts


# Fixed code only. Never accept JS, selectors, credentials, forms, links or a task from the caller.
# Return page text, preserving table cell boundaries. Hidden text and interactive controls are excluded.
_EXTRACT = r"""url => {
    if (location.href !== url || !document.body || document.querySelector(
        'input[type=password],input[autocomplete=one-time-code],[contenteditable=true],[role=dialog]')) return '';
    const root = document.querySelector('main,[role=main],article') || document.body;
    const walk = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    const lines = [];
    let previous = null, row = null, size = 0, count = 0;
    while (walk.nextNode()) {
        if (++count > 20000) return '';
        const node = walk.currentNode, el = node.parentElement;
        if (!el || el.closest('head,script,style,noscript,template,form,button,input,textarea,select,iframe,object,' +
            'nav,aside,footer,dialog,[hidden],[aria-hidden=true],[inert],[contenteditable],[role=textbox],[role=button]')) continue;
        const text = node.textContent.replace(/\s+/g, ' ').trim();
        if (!text || !el.checkVisibility({opacityProperty:true,visibilityProperty:true})) continue;
        const range = document.createRange();
        range.selectNodeContents(node);
        const rect = range.getBoundingClientRect();
        if (!rect.width || !rect.height || rect.right <= 0 || rect.bottom + scrollY <= 0) continue;
        const cell = el.closest('th,td'), inRow = cell && cell.closest('tr');
        const block = cell || el.closest('p,li,h1,h2,h3,h4,h5,h6,div') || el;
        const sep = !lines.length ? '' : previous === block ? ' ' : inRow && inRow === row ? '\t' : '\n';
        size += sep.length + text.length;
        if (size > 4000) return '';
        lines.push(sep + text);
        previous = block;
        row = inRow;
    }
    return location.href === url ? lines.join('') : '';
}"""


async def _extract(page, url):
    if page.is_closed() or page.url != url:
        raise ValueError()
    await page.bring_to_front()
    text = await page.evaluate(_EXTRACT, url)
    if (page.is_closed() or page.url != url or not isinstance(text, str) or not text.strip()
            or len(text.encode("utf-16-le")) > 8000 or _SECRET.search(text)):
        raise ValueError()
    return text


@asynccontextmanager
async def isolated_page(context, url, valid=lambda:True):
    # No storage state or login data crosses this boundary. Network and script
    # restrictions apply only to the new tab, before its first website request.
    page=await context.new_page()
    try:
        # Chromium's local pipe pauses *every* request, including redirect hops.
        # No remote debugging socket, session cookie transfer, replay or secondary fetches.
        session = await context.new_cdp_session(page)
        await session.send("Emulation.setScriptExecutionDisabled", {"value":True})
        admitted = False

        allowed = []

        async def handle(event):
            nonlocal admitted
            req = event["request"]
            allow = (not admitted and valid() and req["url"] == url and req["method"] == "GET"
                     and event.get("resourceType") == "Document" and not event.get("redirectedRequestId"))
            admitted |= allow
            # Desktop-only, one-use permit. No redirect or secondary requests.
            if allowed and not event.get("redirectedRequestId") and event.get("resourceType") in {"XHR","Fetch","Document"}:
                operation = (req["url"], req["method"], req.get("postData"))
                if (operation == allowed[0] and valid() and ((operation[1]=="POST") ==
                        (event.get("resourceType")=="Document"))):
                    allowed.clear()
                    allow = True
            with suppress(Exception):
                if allow:
                    await session.send("Fetch.continueRequest", {"requestId": event["requestId"]})
                else:
                    await session.send("Fetch.failRequest", {"requestId": event["requestId"],
                                                             "errorReason": "BlockedByClient"})

        session.on("Fetch.requestPaused", handle)
        await session.send("Fetch.enable", {"patterns": [{"urlPattern": "*", "requestStage": "Request"}]})
        response = await page.goto(url, timeout=12000, wait_until="domcontentloaded")
        if (not admitted or not response or not response.ok or response.url != url or
                response.headers.get("content-type", "").split(";")[0].strip().lower() not in ("text/html", "text/plain")):
            raise ValueError()
        yield page, allowed
    finally:
        with suppress(Exception):
            await page.close()


@asynccontextmanager
async def fresh_context(url, parts, *, scripts=False):
    from playwright.async_api import async_playwright
    # Private addresses must be explicitly pinned in the employee-side managed sites file.
    # Resolve an unconfigured public site once and pin Chrome to the checked destination.
    args = []
    if not any(isinstance(s, dict) and s.get("url") == url for s in sites().values()):
        ips = await asyncio.wait_for(asyncio.get_running_loop().getaddrinfo(
            parts.hostname, parts.port or 443, type=socket.SOCK_STREAM), 3)
        if not ips or not all(ipaddress.ip_address(entry[4][0]).is_global for entry in ips):
            raise ValueError()
        address = ips[0][4][0]
        pinned = f"[{address}]" if ":" in address else address
        args = [f"--host-resolver-rules=MAP {parts.hostname} {pinned}", "--no-proxy-server"]
    async with async_playwright() as runtime:
        executable = os.environ.get("BROWSER_EXECUTABLE_PATH")
        browser = await runtime.chromium.launch(headless=False, chromium_sandbox=True, args=args,
                                                **({"executable_path": executable} if executable else {}))
        try:
            context = await browser.new_context(java_script_enabled=scripts, service_workers="block",
                                                accept_downloads=False)
            yield context
        finally:
            await browser.close()


@asynccontextmanager
async def approved_origin(body, desktop, browsers, *, interactive=False):
    if interactive:
        from .crew_dynamic_gate import entry_parts
        parts = entry_parts(body,desktop)
    else:
        parts = validate(body, desktop)
    if (os.environ.get("BROWSER_DESKTOP_SESSION") != "1" or os.environ.get("BROWSER_INTERACTIVE_HEADED") != "true"
            or _BUSY.locked()):
        raise ValueError()
    async with _BUSY:
        result = {k: body[k] for k in ("device", "tenant", "url")}
        url = body["url"]
        for key, session in list(browsers.sessions.items()):
            if session.owner != body["owner"] or origin(session.config["url"]) != origin(url):
                continue
            if session.page.is_closed() or not session.browser.is_connected():
                continue
            # Never navigate or interact with an existing, potentially signed-in page.
            # Refuse even a fresh connection when its owner has taken control on this origin.
            if key not in body["sessions"] or session.lock.locked():
                raise ValueError()
            async with session.lock:
                if (session.human_until or session.pending or session.uncertain or session.blocked_navigation
                        or time.monotonic()-session.touched > 1800):
                    raise ValueError()
                if session.page.url != url:
                    raise ValueError()
                yield dict(result, session=key), session, parts
                return
        yield dict(result, session=""), None, parts


@asynccontextmanager
async def approved_page(body, desktop, browsers, preview=None):
    async with approved_origin(body, desktop, browsers) as (result, current, parts):
        if current:
            yield result, current.page, None
            return
        async with AsyncExitStack() as opened:
            context = await opened.enter_async_context(fresh_context(body["url"],parts))
            page, allowed = await opened.enter_async_context(isolated_page(context,body["url"]))
            if preview is not None:
                preview.append(opened)
            yield result, page, allowed


async def read_page(body, desktop, browsers):
    async with approved_page(body, desktop, browsers) as (result, page, allowed):
        return dict(result, text=await _extract(page, result["url"]))

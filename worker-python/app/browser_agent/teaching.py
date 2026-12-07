"""Opt-in navigation demonstrations during voluntary human takeover.

Capture only trusted top-level link clicks. No keyboard events, form values,
page text, credentials, URLs with parameters, or cross-origin destinations.
Other gestures are counted as unsupported, not invented as replay actions.
"""
import contextvars
import json
import re
import secrets
from urllib.parse import urlsplit

register_teaching = contextvars.ContextVar("browser_register_teaching", default=None)

def safe_route(url, hosts):
    try:
        p = urlsplit(url)
        if (p.scheme not in {"http", "https"} or p.hostname not in hosts or p.username or p.password
                or p.query or len(url) > 600
                or (p.fragment and not re.fullmatch(r"/[A-Za-z0-9/_\-.]*", p.fragment))
                or not re.fullmatch(r"/?[A-Za-z0-9/_\-.]*", p.path)
                or re.search(r"login|logout|signin|signout|oauth|auth|password|token|captcha|verify|submit|delete|remove|send|confirm|approve|purchase|checkout|payment|reset|action|session", p.path+"/"+p.fragment, re.I)
                or re.search(r"[A-Za-z0-9_-]{24,}|\d{5,}", p.path+"/"+p.fragment)):
            return None
        return url
    except (ValueError, TypeError):
        return None

_SCRIPT = r"""
(() => {
  const topFrame = window.top === window;
  const send = globalThis[BINDING];
  if (typeof send !== 'function') return;
  const emit = (x) => { try { send(JSON.stringify(x)); } catch {} };
  document.addEventListener('click', e => {
    if (!e.isTrusted) return;
    if (!topFrame) { emit({kind:'unsupported'}); return; }
    const a = e.composedPath().find(n => n instanceof HTMLAnchorElement);
    if (!a || e.button !== 0 || e.ctrlKey || e.metaKey || e.shiftKey || e.altKey ||
        a.hasAttribute('download') || (a.target && a.target !== '_self')) {
      emit({kind:'unsupported'}); return;
    }
    try {
      const u = new URL(a.href), here = new URL(location.href);
      if (u.origin !== here.origin || u.search || here.search || (u.hash && !/^#\/[A-Za-z0-9/_\-.]*$/.test(u.hash)) || (here.hash && !/^#\/[A-Za-z0-9/_\-.]*$/.test(here.hash))) {
        emit({kind:'unsupported'}); return;
      }
      emit({kind:'link', before: here.href, after: u.href});
    } catch { emit({kind:'unsupported'}); }
  }, {capture:true, passive:true});
  // Do not read values, keys, labels or input events' content.
  document.addEventListener('input', e => { if(e.isTrusted) emit({kind:'unsupported'}); }, {capture:true, passive:true});
  document.addEventListener('submit', e => { if(e.isTrusted) emit({kind:'unsupported'}); }, {capture:true, passive:true});
})();
"""

class NavigationTeaching:
    def __init__(self, browser, hosts):
        self.browser = browser
        self.hosts = set(hosts)
        self.events = []
        self.active = False
        self.unsupported = False
        self.session = None
        self.script = None
        self.binding = "finflow_teach_" + secrets.token_hex(12)
        self.start_url = None
        self.target_id = None

    def accept(self, event, session_id):
        if not self.active or session_id != self.session.session_id or event.get("name") != self.binding:
            return
        try:
            payload = event.get("payload", "")
            if len(payload) > 1600 or len(self.events) >= 60:
                self.unsupported = True
                return
            value = json.loads(payload)
            before = safe_route(value.get("before", ""), self.hosts)
            after = safe_route(value.get("after", ""), self.hosts)
            if (value.get("kind") != "link" or not before or not after or before == after
                    or urlsplit(before).netloc != urlsplit(after).netloc
                    or urlsplit(before).scheme != urlsplit(after).scheme):
                self.unsupported = True
                return
            if (self.events[-1]["after"] if self.events else self.start_url) != before:
                self.unsupported = True
                return
            self.events.append({"before": before, "after": after})
        except (ValueError, TypeError, AttributeError):
            self.unsupported = True

    async def start(self):
        self.start_url = safe_route(await self.browser.get_current_page_url(), self.hosts)
        if not self.start_url:
            self.unsupported = True
            return False
        tabs = await self.browser.get_tabs()
        if len(tabs) != 1:
            self.unsupported = True
            return False
        self.target_id = tabs[0].target_id
        self.session = await self.browser.get_or_create_cdp_session()
        client = self.session.cdp_client
        sid = self.session.session_id
        client.register.Runtime.bindingCalled(self.accept)
        try:
            tree = await client.send.Page.getFrameTree(session_id=sid)
            if tree["frameTree"].get("childFrames"):
                self.unsupported = True
                return False
            await client.send.Runtime.enable(session_id=sid)
            await client.send.Runtime.addBinding({"name":self.binding, "executionContextName":self.binding}, session_id=sid)
            self.active = True
            script = _SCRIPT.replace("BINDING", json.dumps(self.binding), 1)
            result = await client.send.Page.addScriptToEvaluateOnNewDocument(
                {"source":script,"worldName":self.binding,"runImmediately":True}, session_id=sid)
            self.script = result["identifier"]
            return True
        except Exception:
            self.unsupported = True
            await self.stop()
            return False

    async def stop(self):
        self.active = False
        if self.session:
            client = self.session.cdp_client
            sid = self.session.session_id
            # No binding events are accepted after control is revoked, even if
            # the current document retains a detached listener until navigation.
            try:
                if self.script:
                    await client.send.Page.removeScriptToEvaluateOnNewDocument({"identifier":self.script}, session_id=sid)
            except Exception:
                self.unsupported = True
            try:
                await client.send.Runtime.removeBinding({"name":self.binding}, session_id=sid)
            except Exception:
                self.unsupported = True
        try:
            current = safe_route(await self.browser.get_current_page_url(), self.hosts)
            if self.target_id:
                tabs = await self.browser.get_tabs()
                if len(tabs) != 1 or tabs[0].target_id != self.target_id:
                    self.unsupported = True
                if self.session:
                    tree = await self.session.cdp_client.send.Page.getFrameTree(session_id=self.session.session_id)
                    if tree["frameTree"].get("childFrames"):
                        self.unsupported = True
        except Exception:
            current = None
        if not current or current != (self.events[-1]["after"] if self.events else self.start_url):
            self.unsupported = True
        return {"steps":self.events if not self.unsupported else [], "unsupported":self.unsupported}

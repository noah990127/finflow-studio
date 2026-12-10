"""In-page controls for Studio's guided Chromium session, isolated from page JS."""
import asyncio
import json
import secrets
from pathlib import Path
from urllib.parse import urlsplit

from .program import origin, SENSITIVE
from .login_prepare import ready_business_page

LABELS = {"recipient": "收件人", "subject": "主题", "body": "正文"}
PRIMARY = True
PANELS = {
    "login": ("登录准备", "请先登录，打开要办理的页面。登录过程不会录制。",
              [["start", "开始示范", PRIMARY]]),
    "starting": ("正在准备", "正在连接本轮资料，请稍候…", []),
    "record": ("示范中", "点击空白输入框即可填写或选择本轮内容。请亲自检查并提交。",
               [["finish", "结束示范", PRIMARY], ["pause", "这步手动办"]]),
    "manual": ("手动办理", "本段操作不录制。下次执行到这里也会等你手动办理。",
               [["resume", "已办好，继续示范", PRIMARY]]),
    "incomplete": ("示范尚不完整", "", [["back", "继续示范", PRIMARY], ["reject", "保留记录并停止"]]),
    "confirm": ("核对结果", "请确认网站已办理成功。保存示范不会再次提交。",
                [["accept", "结果正确，保存", PRIMARY], ["back", "继续示范"], ["reject", "结果不对"]]),
    "saving": ("已结束", "正在返回 Studio，请勿重复提交。", []),
    "loginReplay": ("确认执行", "请先登录。继续后将按示范办理一次，可能包含提交操作。",
                    [["run", "已登录，办理一次", PRIMARY], ["cancel", "取消"]]),
    "running": ("正在办理", "正在按示范执行，请勿重复操作。", []),
    "help": ("请协助", "请完成示范时指定的手动步骤，然后继续。",
             [["continue", "已办好，继续", PRIMARY], ["cancel", "停止"]]),
    "review": ("核对结果", "请核对本轮实际办理结果。确认不会再次提交。",
               [["accept", "结果正确", PRIMARY], ["reject", "结果不对"]]),
}


class PageAssist:
    def __init__(self, page, entry, handler):
        self.page, self.entry, self.handler = page, entry, handler
        self.world = "nexus-" + secrets.token_hex(16)
        self.frame = None
        self.contexts = set()
        self.current = None
        self.lock = asyncio.Lock()
        self.fields = {}
        self.file_count = 0
        self.used = set()
        self.note = ""
        self.mode = "login"
        self.message = ""
        self.error = False

    async def install(self):
        self.cdp = await self.page.context.new_cdp_session(self.page)
        self.cdp.on("Runtime.executionContextCreated", self.created)
        self.cdp.on("Runtime.executionContextDestroyed", lambda e: self.contexts.discard(e["executionContextId"]))
        self.cdp.on("Runtime.executionContextsCleared", lambda *_: self.contexts.clear())
        self.cdp.on("Runtime.bindingCalled", self.dispatch)
        await self.cdp.send("Runtime.enable")
        await self.cdp.send("Page.enable")
        self.frame = (await self.cdp.send("Page.getFrameTree"))["frameTree"]["frame"]["id"]
        await self.cdp.send("Runtime.addBinding", {"name":"__nexusDispatch", "executionContextName":self.world})
        p = urlsplit(self.entry)
        site = f"{p.scheme}://{p.netloc}"
        script = Path(__file__).with_name("page_assist.js").read_text().replace(
            "__ALLOWED_ORIGIN__", "new URL(" + json.dumps(site) + ").origin")
        await self.cdp.send("Page.addScriptToEvaluateOnNewDocument",
                            {"source":script, "worldName":self.world, "runImmediately":True})

    def created(self, event):
        ctx = event["context"]
        aux = ctx.get("auxData", {})
        if ctx.get("name")==self.world and aux.get("frameId")==self.frame and not aux.get("isDefault"):
            self.contexts.add(ctx["id"])

    async def dispatch(self, event):
        cid = event["executionContextId"]
        if event["name"]!="__nexusDispatch" or cid not in self.contexts:
            return
        async with self.lock:
            try:
                if cid not in self.contexts or origin(self.page.url)!=origin(self.entry):
                    return
                payload = json.loads(event["payload"])
                action = payload["action"]
                if action=="ready":
                    self.current = cid
                    await self.render()
                elif cid==self.current and (action in [b[0] for b in PANELS[self.mode][2]]
                        or self.mode=="record" and action in {"fill","ambiguous"}):
                    await self.handler(action, payload)
            except Exception as exc:
                await self.show(self.mode, str(exc) if isinstance(exc,ValueError) else "未能完成此操作，请检查网页后再试。", True)

    async def show(self, mode, message="", error=False):
        self.mode, self.message, self.error = mode, message, error
        await self.render()

    async def render(self):
        if self.current not in self.contexts:
            return
        title, message, buttons = PANELS[self.mode]
        message = self.message or message
        if self.mode=="record" and not self.fields and not self.message:
            message = "请在网页上照常办理一次，完成后点击「结束示范」。"
        if self.mode=="record" and self.note:
            message += "\n" + self.note
        state = dict(mode=self.mode,title=title,message=message,buttons=buttons,
                     keys=list(self.fields),used=list(self.used),error=self.error)
        try:
            await self.cdp.send("Runtime.evaluate", {"contextId":self.current,
                "expression":"globalThis.__nexusUI?.render("+json.dumps(state)+")"})
        except Exception:
            # A navigation destroys the old world. The next one requests state.
            self.current = None

    async def fill(self, capture, payload):
        key, selector = payload["key"], payload["selector"]
        if key not in self.fields or key not in LABELS:
            raise ValueError("本轮没有可用的填写内容")
        await ready_business_page(self.page, self.entry)
        loc = self.page.locator(selector)
        if await loc.count()!=1 or not await loc.is_visible() or not await loc.is_editable():
            raise ValueError("无法唯一确认填写位置，请点击具体输入框。")
        target = await loc.element_handle(timeout=1500)
        info = await target.evaluate("""e=>({
            active:document.activeElement===e,
            hint:[e.id,e.name,e.type,e.autocomplete,e.placeholder,e.getAttribute('aria-label')].join(' '),
            empty:!(e.isContentEditable?e.innerText:e.value).trim()
        })""")
        if not info["active"] or not info["empty"] or SENSITIVE.search(info["hint"]):
            raise ValueError("焦点或内容已变化，未覆盖原有内容。")
        text = self.fields[key]
        if origin(self.page.url)!=origin(self.entry):
            raise ValueError("请返回原业务网站")
        # The exact locator is pinned to the checked element for the live fill.
        # Store the native statement ourselves even when Codegen emits no input.
        capture.writing = True
        try:
            await target.fill(text, timeout=3000)
            await asyncio.sleep(.15)
            actual = await target.evaluate("e=>e.isConnected ? (e.isContentEditable?e.innerText:e.value) : null")
            if actual is None or actual.replace("\r\n","\n").strip()!=text.replace("\r\n","\n").strip():
                raise ValueError("网页没有保留完整内容，请检查输入框。")
            capture.actions.append({"action":"fill","field":key,
                                    "code":f"    page.locator({selector!r}).fill({text!r})"})
            capture.flush()
            self.used.add(key)
        finally:
            capture.writing = False
        await self.show("record", "已填入"+LABELS[key]+"，请核对。完成网页操作后点击「结束示范」。")

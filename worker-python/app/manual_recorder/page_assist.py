"""In-page controls for Studio's guided Chromium session, isolated from page JS."""
import asyncio
import json
import secrets
from pathlib import Path
from urllib.parse import urlsplit

from . import downloads
from .program import origin, SENSITIVE
from .context_evidence import DESCRIBE_JS, normalize_state
from .conditions import wait_until
from .field_text import observed_text_matches
from .login_prepare import ready_business_page

LABELS = {"recipient": "收件人", "subject": "主题", "body": "正文"}
PRIMARY = True
PANELS = {
    "login": ("还没开始记录", "先登录，再点「开始示范」，然后做第一步。比如发邮件，先点下面的按钮，再点「写信」。已在空白写信页？开始后再填写。",
              [["start", "开始示范", PRIMARY]]),
    "starting": ("正在准备", "正在连接本轮资料，请稍候…", []),
    "record": ("示范中", "照常操作，助手会在空白输入框填入本轮内容。",
               [["finish", "结束示范", PRIMARY], ["pause", "暂停记录"]]),
    "manual": ("已暂停记录", "现在的操作不会保存，下次也要手动完成。要记录填写和提交，请先继续示范。",
               [["resume", "已办好，继续示范", PRIMARY]]),
    "incomplete": ("这次示范还不能复用", "", [["back", "继续示范", PRIMARY], ["reject", "保留记录并停止"]]),
    "confirm": ("核对结果", "先看网站有没有成功提示或本次办理记录。保存示范不会再次提交。",
                [["accept", "结果正确，保存", PRIMARY], ["back", "继续示范"], ["reject", "结果不对"]]),
    "saving": ("已结束", "正在返回 Studio，请勿重复提交。", []),
    "loginReplay": ("确认执行", "请先登录。继续后将按示范办理一次，可能包含提交操作。",
                    [["run", "已登录，办理一次", PRIMARY], ["cancel", "取消"]]),
    "running": ("正在办理", "正在按示范执行，请勿重复操作。", []),
    "help": ("请协助", "请完成示范时指定的手动步骤，然后继续。",
             [["continue", "已办好，继续", PRIMARY], ["cancel", "停止"]]),
    "review": ("核对结果", "请查看网站的成功提示或本次办理记录。确认不会再次提交。",
               [["accept", "结果正确", PRIMARY], ["reject", "结果不对"]]),
}


class PageAssist:
    def __init__(self, page, entry, handler, *, download_batch=None):
        self.download_batch = download_batch
        self.download_status = []
        self.meeting = bool(download_batch and (download_batch.parent.parent/"meeting-demo").exists())
        self.page, self.entry, self.handler = page, entry, handler
        self.world = "nexus-" + secrets.token_hex(16)
        self.frame = None
        self.contexts = set()
        self.current = None
        self.lock = asyncio.Lock()
        self.fields = {}
        self.review_fields = set()
        self.file_count = 0
        self.files_recorded = 0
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

        if self.download_batch:
            watcher = asyncio.create_task(self.watch_downloads())
            self.page.once("close", lambda *_: watcher.cancel())

    async def watch_downloads(self):
        while not self.page.is_closed():
            records = [{"name": item["name"], "state": item.get("projectState", "demo" if self.meeting else "pending")}
                       for item in downloads.items(self.download_batch)]
            if records != self.download_status:
                self.download_status = records
                if self.current in self.contexts:
                    try:
                        await self.cdp.send("Runtime.evaluate", {"contextId": self.current,
                            "expression": "globalThis.__nexusUI?.updateDownloads("+json.dumps(records)+")"})
                    except Exception:
                        pass  # A new document receives the latest receipts when it renders.
            await asyncio.sleep(0.5)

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
                await self.show(self.mode, str(exc) if isinstance(exc,ValueError) else "助手未能记录这一步。若网站已提交，请勿重复操作。", True)

    async def show(self, mode, message="", error=False):
        self.mode, self.message, self.error = mode, message, error
        await self.render()

    async def render(self):
        if self.current not in self.contexts:
            return
        title, message, buttons = PANELS[self.mode]
        message = self.message or message
        if self.mode=="record" and not self.fields and not self.message:
            message = "照常在网页上操作一次。看到网站的办理结果后，再点「结束示范」。"
        if self.mode in {"confirm","review"} and "recipient" in (self.fields or self.review_fields) and not self.message:
            message = "到「已发送」找刚才那封邮件，核对时间、收件人、主题、正文" + (
                "和附件" if self.file_count else "") + "。只有草稿或找不到本次记录，请选「结果不对」。这里不会再次发送。"
        if self.mode=="record" and "recipient" in self.fields and not self.used and not self.message:
            message = "请打开写信页。已经在写信页就直接填写。"
        if self.mode=="record" and self.note:
            message += "\n" + self.note
        if self.meeting and not self.message:
            message = {
                "login": "确认已打开本场会议详情，登录后点「开始示范」。",
                "record": "导出一份口水稿，下载完成后点「结束示范」。",
                "confirm": "核对文件名。保存后会归档原稿，按同样的操作处理本批其他会议。",
            }.get(self.mode, message)
        state = dict(mode=self.mode,title=title,message=message,buttons=buttons,
                     keys=list(self.fields),used=list(self.used),error=self.error,downloads=self.download_status,
                     filesPending=self.files_recorded < self.file_count)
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
        editor = normalize_state(await target.evaluate(DESCRIBE_JS))
        slot = capture.begin_fill(key, selector, text, editor["chain"] if editor else None)
        verified = False
        try:
            await target.fill(text, timeout=3000)
            await wait_until(lambda: observed_text_matches(target,text),seconds=8,
                             message=LABELS[key]+"填写结果未能在时限内核实，请核对当前页面。")
            verified = True
        finally:
            capture.end_fill(slot, verified)
        self.used.add(key)
        await self.show("record")

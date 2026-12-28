"""One-shot operations on the paired employee's visible Chromium. Never exposed to the HTTP runner."""
import asyncio
import base64
from contextlib import AsyncExitStack
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sys
import time
import unicodedata
from urllib.parse import urlsplit, urlencode

from .crew_files import TYPES, MAX_BYTES, save_report, validate_report
from .crew_read import approved_page, isolated_page, validate, _SECRET
from .engine import origin

TOOLS = {"BROWSER_FORM", "BROWSER_SUBMIT", "BROWSER_DOWNLOAD"}
BASE = {"device","tenant","owner","url","sessions"}
_DANGER = re.compile(r"(?i)密码|口令|令牌|验证码|手机号|身份证|密钥|银行卡|账户|账号|登[录出]|审批|批准|签[字署]|"
                     r"上传|删除|支付|转账|付款|下单|授权|权限|发布|发送|开通|邀请|分享|采购|合同|薪资|汇款|收款|退款|"
                     r"password|authoriz|otp|secret|token|account|user.?name|cookie|login|sign.?in|delete|remove|approve|"
                     r"signat|logout|purchase|order|checkout|transfer|payment|payroll|bank|card|billing|confirm|invite|"
                     r"publish|upload|recipient|share|grant|revoke|refund|withdraw|purchase|transfer|transaction|permissions?|"
                     r"address|passport|national.?id|tax.?id|phone|mobile|salary|credit|debit|ssn\b|passcode|pin\b|"
                     r"approve|admin|security|invite|consent|\bpay\b|员工号|工号|住址|电话|护照|税号|密保|开户|报销|"
                     r"授权|处置|签批|核准|发放|分配权限|注销|退订|签约|工资|https?://|[\w.-]+@[\w.-]+\.")
_SUBMIT = re.compile(r"(?i)(?:提交|submit).{0,10}(?:表单|申请单|form)|"
                     r"(?:表单|申请单|form).{0,20}(?:并提交|后提交|确认提交|提交该表|then submit)")
_NEGATIVE = re.compile(r"(?i)不|禁止|避免|无需|只填|仅填|暂缓|取消|别|勿|人工提交|自行提交|"
                       r"本人提交|自己提交|手动提交|\b(no|never|not|without|don't|only fill)\b")
_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_-]{0,39}")
_FORM = r"""({url,values,empty}) => {
    if (document.querySelector('script,noscript') || document.getElementsByTagName('*').length > 4000 ||
        Array.from(document.querySelectorAll('*')).some(e=>e.getAttributeNames().some(a=>/^on/i.test(a)))) return null;
    if (location.href !== url || document.forms.length !== 1 ||
        document.querySelector('base,iframe,object,embed,meta[http-equiv=refresh i],[contenteditable],input[type=password],input[type=file]')) return null;
    const form = document.forms[0];
    if (form.action !== url || form.method !== 'post' || form.target || form.acceptCharset && !/^utf-8$/i.test(form.acceptCharset) ||
        form.enctype !== 'application/x-www-form-urlencoded' || form.noValidate) return null;
    const rows = [];
    let submit = '';
    for (const el of form.elements) {
        if (el.disabled || !el.checkVisibility({opacityProperty:true,visibilityProperty:true}) ||
            !el.getBoundingClientRect().width || !el.getBoundingClientRect().height ||
            !form.contains(el) || el.hasAttribute('formaction') || el.hasAttribute('formmethod') ||
            el.hasAttribute('formtarget') || el.hasAttribute('formenctype') || el.hasAttribute('formnovalidate') ||
            el.hasAttribute('dirname') || el.hasAttribute('autocomplete') && el.autocomplete !== 'off') return null;
        if (el.type === 'submit' && !submit && !el.name) {
            submit = (el.innerText || el.value || '').trim();
            continue;
        }
        if (!['text','textarea'].includes(el.type) || el.readOnly || !el.name ||
            !el.labels || el.labels.length !== 1 || !el.labels[0].checkVisibility()) return null;
        const label = el.labels[0].innerText.trim().replace(/[：:* ]+$/,'');
        if (empty && el.value) return null;
        if (values) {
            if (!Object.hasOwn(values,el.name) || el.value !== '') return null;
            el.value = values[el.name];
            if ((el.minLength>=0 && el.value.length<el.minLength) ||
                (el.maxLength>=0 && el.value.length>el.maxLength) || !el.checkValidity()) return null;
        }
        rows.push({name:el.name, label, value:el.value});
    }
    const summary = document.title + ' ' + document.body.innerText;
    return summary.length>2000 ? null : {rows,submit,summary};
}"""
# Only used for a same-origin GET. Forms always use the website’s own HTML submit control.
_REQUEST = r"""async ({url,limit,type}) => {
    const controller = new AbortController();
    const timer = setTimeout(()=>controller.abort(),12000);
    try {
        const response = await fetch(url, {method:'GET',redirect:'error',mode:'same-origin',cache:'no-store',
            signal:controller.signal});
        if (!response.ok || response.url !== url || response.redirected) return null;
        const mime = (response.headers.get('content-type') || '').split(';')[0].toLowerCase().trim();
        if (mime !== type && mime!=='application/octet-stream') return null;
        if (Number(response.headers.get('content-length')) > limit || !response.body) return null;
        const stream = response.body.getReader(), pieces=[];
        let total=0;
        while(true){
            const {done,value}=await stream.read();
            if(done) break;
            total+=value.length;
            if(total>limit){controller.abort();return null;}
            for(let i=0;i<value.length;i+=8192) pieces.push(String.fromCharCode(...value.subarray(i,i+8192)));
        }
        return btoa(pieces.join(''));
    } finally {clearTimeout(timer);}
}"""
_LINKS = r"""() => Array.from(document.querySelectorAll('a[href]')).filter(
    a=>a.checkVisibility({opacityProperty:true,visibilityProperty:true}) && a.getBoundingClientRect().width &&
       a.getBoundingClientRect().height && !a.closest('[hidden], [aria-hidden=true], [inert]'))
    .slice(0,101).map(a=>({url:a.href,label:a.innerText.trim().slice(0,200)}))"""


def safe(text, size):
    return isinstance(text,str) and 0 < len(text) <= size and not _SECRET.search(text) and all(
        c=="\n" or unicodedata.category(c) not in {"Cf","Cs","Cc","Zp","Zl"} for c in text)


async def native_confirm(summary):
    """User-owned dialog. No acknowledgement from an HTML element, WSS peer or model can approve it."""
    title = "Databuddy · 确认提交网页表单"
    if sys.platform == "win32":
        import ctypes
        from ctypes import wintypes
        dialog = ctypes.windll.user32.MessageBoxTimeoutW
        dialog.argtypes = [wintypes.HWND, wintypes.LPCWSTR, wintypes.LPCWSTR,
                           wintypes.UINT, wintypes.WORD, wintypes.DWORD]
        # MB_YESNO, default No, warning, foreground, topmost. IDYES is the only positive result.
        return await asyncio.to_thread(dialog,None,summary,title,0x50134,0,39000) == 6
    import tkinter as tk
    root = tk.Tk()
    try:
        root.title(title)
        root.attributes("-topmost", True)
        result = None
        def answer(value):
            nonlocal result
            result = value
        root.protocol("WM_DELETE_WINDOW", lambda:answer(False))
        root.bind("<Escape>",lambda _:answer(False))
        tk.Label(root,text=summary,justify="left",wraplength=600,padx=22,pady=16).pack()
        yes=tk.Button(root,text="确认提交",command=lambda:answer(True),width=16)
        yes.pack(side="right",padx=16,pady=12)
        cancel=tk.Button(root,text="取消",command=lambda:answer(False),width=16)
        cancel.pack(side="left",padx=16,pady=12)
        cancel.focus_force()
        root.update()
        if root.winfo_height()>root.winfo_screenheight()-50 or root.winfo_width()>root.winfo_screenwidth()-50:
            return False
        until=time.monotonic()+39
        while result is None and time.monotonic()<until:
            root.update()
            await asyncio.sleep(.04)
        return result is True
    finally:
        root.destroy()


def choose_link(body, links):
    task = body["task"]
    if (len(links)>100 or not re.search(r"(?i)下载|导出|download|export",task) or
            re.search(r"(?i)(?:无需|不|勿|别|禁止|避免|never|do not|without|don't).{0,10}(?:下载|导出|download|export)",task)):
        raise ValueError()
    types = [t for t,pattern in {"xlsx":"excel|xlsx","csv":"csv","pdf":"pdf"}.items() if re.search(pattern,task,re.I)]
    filenames=set(re.findall(r"(?<![a-zA-Z0-9_.-])[a-zA-Z0-9_-]{1,96}\.(?:xlsx|pdf|csv)(?![a-zA-Z0-9_.-])",task,re.I))
    if len(filenames)>1:
        raise ValueError()
    matching = []
    for entry in links:
        url = entry["url"]
        try:
            parts = validate({**{k:body[k] for k in BASE},"url":url},body)
        except ValueError:
            continue
        name=parts.path.rsplit("/",1)[-1]
        suffix=name.split(".")[-1].lower()
        if (origin(url)!=origin(body["url"]) or not re.fullmatch(r"[A-Za-z0-9_-]{1,96}\.(?:xlsx|csv|pdf)",name,re.I)
                or _DANGER.search(parts.path+" "+entry["label"])):
            continue
        named = name in filenames
        if filenames and not named:
            continue
        labelled = len(entry["label"])>=3 and entry["label"] in task
        if named or not types or suffix in types:
            matching.append((2 if named else 1 if labelled else 0,url,suffix))
    if not matching:
        raise ValueError()
    selected = sorted(set(matching),reverse=True)
    if len(selected)>1 and selected[0][0]==selected[1][0]:
        raise ValueError()
    return selected[0][1:]


async def isolated(page, expression, args):
    # A signed page may override JS globals. Never run a download through the page's own fetch().
    session = await page.context.new_cdp_session(page)
    try:
        frame=(await session.send("Page.getFrameTree"))["frameTree"]["frame"]["id"]
        world=await session.send("Page.createIsolatedWorld",{"frameId":frame})
        answer=await session.send("Runtime.callFunctionOn",{
            "functionDeclaration":expression,"arguments":[{"value":args}],"executionContextId":world["executionContextId"],
            "returnByValue":True,"awaitPromise":True})
        if "exceptionDetails" in answer:
            raise ValueError()
        return answer["result"].get("value")
    finally:
        await session.detach()


def fields(body, form):
    task = body["task"]
    if (not form or not 1<=len(form["rows"])<=6 or len(body["url"])>220 or
            not re.fullmatch(r"提交(?:表单|信息|报告)?|保存|登记|submit|save",form["submit"],re.I) or
            _DANGER.search(unicodedata.normalize("NFKC",form["summary"]+" "+urlsplit(body["url"]).path+" "+task.replace(body["url"],""))) or
            not re.search(r"(?i)填[写报入表好完充]|预填|录入|fill|submit|提交.{0,10}(?:表单|申请单)",task)):
        raise ValueError()
    if body["tool"]=="BROWSER_SUBMIT" and (not _SUBMIT.search(task) or _NEGATIVE.search(task)):
        raise ValueError()
    result = {}
    for row in form["rows"]:
        name,label = row["name"],row["label"]
        if (not _NAME.fullmatch(name) or not re.fullmatch(r"[\w -]{1,28}",label)
                or _DANGER.search(name+" "+label) or name in result or row["value"]):
            raise ValueError()
        values = re.findall(r"(?m)^[ \t]*"+re.escape(label)+r"[ \t]*[:：][ \t]*([^\n]+)$",task)
        if (len(values)!=1 or not values[0].strip() or len(values[0])>80 or _DANGER.search(values[0])
                or re.search(r"[<>]|\d{11,}|(?i:gh[pousr]_|sk-|github_pat_|bearer )",values[0])):
            raise ValueError()
        result[name]=values[0].strip()
    if len(set(r["label"] for r in form["rows"]))!=len(result) or sum(map(len,result.values()))>240:
        raise ValueError()
    return result


def marker_path(body):
    ident=hashlib.sha256("\n".join(body[k] for k in ("tenant","owner","operationId","tool")).encode()).hexdigest()
    root = Path(os.environ["BROWSER_AGENT_DATA_DIR"])
    root.mkdir(parents=True, mode=0o700, exist_ok=True)
    return root/("web-"+ident+".used")


def consume(body):
    # Durable before the first potential POST. No retry after a crash or lost acknowledgement.
    marker=marker_path(body)
    fd=os.open(marker,os.O_EXCL|os.O_WRONLY|os.O_CREAT,0o600)
    with os.fdopen(fd,"wb") as stream:
        stream.write(b"used\n")
        stream.flush()
        os.fsync(stream.fileno())


class SignedForm:
    """Read the original tab only. The new context tab shares browser-managed login, never copied storage."""
    def __init__(self, browsers, result):
        self.browsers=browsers
        self.key=result["session"]
        self.url=result["url"]
        self.session=browsers.sessions[self.key]
        self.main=self.session.page
        self.epoch=self.session.account_epoch
        self.changed=False

    def navigated(self,frame):
        if frame is self.main.main_frame:
            self.changed=True

    def valid(self):
        s=self.session
        return (self.browsers.sessions.get(self.key) is s and s.user_authorized and self.main is s.page and
                not self.changed and not self.main.is_closed() and self.main.url==self.url and
                self.epoch==s.account_epoch and not s.pending and not s.human_until and
                not s.uncertain and not s.blocked_navigation and time.monotonic()-s.touched<=1800)

    async def inspect(self):
        if not self.valid():
            raise ValueError()
        return await isolated(self.main,_FORM,{"url":self.url,"empty":True})

    async def open(self, stack, preview):
        self.main.on("framenavigated",self.navigated)
        stack.callback(self.main.remove_listener,"framenavigated",self.navigated)
        self.original=await self.inspect()
        if not self.original:
            raise ValueError()
        opened=await stack.enter_async_context(AsyncExitStack())
        preview.append(opened)
        page,permit=await opened.enter_async_context(isolated_page(self.main.context,self.url,self.valid))
        if await page.evaluate(_FORM,{"url":self.url,"empty":True})!=self.original:
            raise ValueError()
        return page,permit

    async def unchanged(self):
        return await self.inspect()==self.original and self.valid()


async def submit_form(page,url,permit,plan):
    # The browser performs native validation and encoding. The one-use CDP guard admits
    # only the exact reviewed body to this document, even if a user changes a field mid-click.
    payload=urlencode([(r["name"],r["value"]) for r in plan["rows"]],safe="*").replace("~","%7E")
    button=page.locator('form button:not([type]), form button[type="submit" i], form input[type="submit" i]')
    async with page.expect_response(lambda r:r.request.method=="POST" and r.url==url,timeout=12000) as pending:
        permit.append((url,"POST",payload))
        await button.click(timeout=3500,no_wait_after=True)
    response=await pending.value
    if (permit or not response.ok or response.request.redirected_from or
            response.request.frame!=page.main_frame or not response.request.is_navigation_request()):
        raise ValueError()
    if response.status==204:
        return
    if (response.headers.get("content-type","").split(";")[0].strip().lower() != "application/json" or
            not 0 < int(response.headers.get("content-length","0")) <= 2048 or response.headers.get("content-encoding")):
        raise ValueError()
    ack=json.loads(await response.body())
    if not isinstance(ack,dict) or ack.get("success") is not True:
        raise ValueError()


class CrewActions:
    """Owned by one authenticated desktop socket; a reconnect never inherits a confirmation."""
    def __init__(self, desktop, browsers):
        self.desktop=desktop
        self.browsers=browsers
        self.pending=None
        self.jobs={}

    def _later(self, stack, delay, page=None):
        async def expire():
            try:
                if page is None:
                    await asyncio.sleep(delay)
                else:
                    async with asyncio.timeout(delay):
                        if not page.is_closed():
                            await page.wait_for_event("close", timeout=0)
            except TimeoutError:
                pass
            finally:
                if self.pending and self.pending[1] is stack:
                    self.pending=None
                await stack.aclose()
        task=asyncio.create_task(expire())
        self.jobs[task]=stack
        task.add_done_callback(self.jobs.pop)
        return task

    async def close(self):
        jobs=self.jobs.copy()
        for job in jobs:
            job.cancel()
        await asyncio.gather(*jobs,return_exceptions=True)
        # Also close a context whose expiry task was canceled before its first event-loop turn.
        for stack in jobs.values():
            await stack.aclose()
        if self.pending:
            await self.pending[1].aclose()
            self.pending=None

    async def prepare(self, body):
        if self.pending or len(self.jobs)>=3 or set(body) != BASE | {"operationId","tool","task"} or body["tool"] not in TOOLS:
            raise ValueError()
        if not re.fullmatch("[a-zA-Z0-9_-]{1,96}",body["operationId"]) or not safe(body["task"],4500):
            raise ValueError()
        validate({k:body[k] for k in BASE},self.desktop)
        if marker_path(body).exists():
            raise ValueError()
        async with AsyncExitStack() as stack:
            preview=[]
            result,page,permit = await stack.enter_async_context(approved_page(
                {k:body[k] for k in BASE},self.desktop,self.browsers,preview))
            url,op=body["url"],body["tool"]
            signed=None
            if permit is None and op!="BROWSER_DOWNLOAD":
                signed=SignedForm(self.browsers,result)
                page,permit=await signed.open(stack,preview)
            await page.bring_to_front()
            if page.url!=url:
                raise ValueError()
            if op=="BROWSER_DOWNLOAD":
                plan=choose_link(body,await isolated(page,_LINKS,None))
            else:
                # No script or network writes while filling. The existing tab is always untouched.
                if permit is None:
                    raise ValueError()
                form=await page.evaluate(_FORM,{"url":url,"empty":True})
                values=fields(body,form)
                plan=await page.evaluate(_FORM,{"url":url,"values":values})
                for row in form["rows"]:
                    row["value"]=values[row["name"]]
                if form!=plan:
                    raise ValueError()
                if op=="BROWSER_SUBMIT":
                    source="当前本人网站会话" if signed else "独立临时会话"
                    summary=source+" · 请核对一次性提交，取消或超时均不会提交。\nPOST "+url+"\n\n"+"\n".join(
                        f'{r["label"]} ({r["name"]})：{r["value"]}' for r in plan["rows"])
                    if not await native_confirm(summary):
                        raise ValueError()
            if not await self.unchanged(body,plan,page,signed):
                raise ValueError()
            nonce=secrets.token_urlsafe(32)
            held=stack.pop_all()
            timer=self._later(held,12)
            self.pending=(nonce,held,body,result,page,permit,plan,timer,time.monotonic()+12,preview,signed)
            return dict(result,nonce=nonce,operationId=body["operationId"],tool=op)

    async def unchanged(self,body,plan,page,signed=None):
        if page.is_closed() or page.url != body["url"]:
            return False
        if body["tool"]=="BROWSER_DOWNLOAD":
            for key,session in list(self.browsers.sessions.items()):
                if session.page is page and (key not in body["sessions"] or session.owner!=body["owner"] or
                        session.pending or session.human_until or session.blocked_navigation or session.uncertain):
                    return False
            return choose_link(body,await isolated(page,_LINKS,None))==plan and page.url==body["url"]
        if signed and not await signed.unchanged():
            return False
        return await page.evaluate(_FORM,{"url":body["url"]})==plan

    async def complete(self, command):
        if self.pending is None:
            raise ValueError()
        nonce,held,body,result,page,permit,plan,timer,deadline,preview,signed=self.pending
        self.pending=None
        # Do not cancel a timer that still owns the context; pass ownership to this call.
        current=held.pop_all()
        timer.cancel()
        async with current:
            if (command!={**{k:v for k,v in body.items() if k!="task"},"nonce":nonce} or
                    time.monotonic()>=deadline or not await self.unchanged(body,plan,page,signed)):
                raise ValueError()
            op=body["tool"]
            if op=="BROWSER_DOWNLOAD":
                if result["session"] and result["session"] not in self.browsers.sessions:
                    raise ValueError()
                link,extension=plan
                if permit is not None:
                    permit.append((link,"GET",None))
                raw=await isolated(page,_REQUEST,{"url":link,"type":TYPES[extension],"limit":MAX_BYTES})
                if not raw or not await self.unchanged(body,plan,page):
                    raise ValueError()
                data,text=await asyncio.to_thread(validate_report,extension,base64.b64decode(raw,validate=True))
                consume(body)
                message=save_report(extension,data,text)
            elif op=="BROWSER_FORM":
                consume(body)
                # Inspect the prefilled values locally. Closing this temporary tab cannot submit it.
                self._later(preview[0].pop_all(),90,page)
                message="已在本机隔离窗口预填 "+str(len(plan["rows"]))+" 个字段，仅供本人核对，未提交。"
            else:
                consume(body)
                await submit_form(page,body["url"],permit,plan)
                if signed and not signed.valid():
                    raise ValueError()
                message="本人已在本机确认提交表单，目标网页已返回成功回执。"
            return dict(result,operationId=body["operationId"],tool=op,text=message)

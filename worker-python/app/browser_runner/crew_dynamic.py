"""Desktop-only, bounded, two-phase UI steps. No commands, scripts or selectors from requests."""
import asyncio
import copy
from contextlib import AsyncExitStack
import re
import secrets
import time
import unicodedata
from urllib.parse import urlsplit

from .crew_actions import BASE, SignedForm, consume, isolated, native_confirm, safe
from .crew_dynamic_gate import Gate, RISK, _CSRF, _WRITE, _lookup, _pairs, entry_parts, url_parts
from .crew_read import _EXTRACT, _SECRET, approved_origin, fresh_context
from .crew_transfer import Transfers, download_button, download_link, upload_file
from .engine import sites

_NAMES={"click":"点击","search":"搜索","next":"翻页","scroll":"滚动","wait":"等待",
        "fill":"填写","select":"选择","check":"勾选","read":"读取","upload":"选择本机文件",
        "download":"下载","submit":"提交"}
_INVALID=re.compile(r"(?i)[<>\\/{}\x60]|\.\.|(?:https?|data|file|javascript|blob):|(?:^|[\s:])[/#.]|"
                    r"\[\w+=|(?:^|\s)(?:xpath|css|id|text)=|=>|\w+@\w+\.|://|"
                    r"gh[pousr]_|github_pat_|sk-[a-z0-9]{12}|\d{11}|bearer\s|"
                    r"account|passcode|mobile|salary|passport|phone|银行卡|工号|电话|手机号|住址")
_SEND=re.compile(r"(?i)提交|确认|保存|发送|上传|下载|导出|添加|创建|修改|变更|取消|同意|设置|"
                 r"\b(save|send|apply|confirm|accept|cancel|submit|download|export|upload|register|create|add)\b")
_SUBMIT=re.compile(r"(?i)(?:提交|保存|登记)(?:表单|报告|信息|记录|进展|反馈|数据)?|(?:submit|save)(?: form| report)?")
_LABEL=re.compile("[a-zA-Z_][a-zA-Z0-9_-]{0,63}")
_SEARCH=re.compile("(?i)search|query|keyword|检索|查询|搜索|关键字|关键词")


def clean(text,limit):
    return (isinstance(text,str) and (not text or safe(text,limit)) and text==text.strip() and "\n" not in text
            and len(text.encode("utf-16-le"))<=2*limit and
            not RISK.search(unicodedata.normalize("NFKC",text)) and
            not _INVALID.search(unicodedata.normalize("NFKC",text)))


def validate_steps(steps):
    if type(steps) is not list or not 1<=len(steps)<=96:
        raise ValueError()
    seen={"upload":0,"download":0}
    for i,s in enumerate(steps):
        if type(s) is not dict or set(s)!={"action","target","value"} or not all(type(x) is str for x in s.values()):
            raise ValueError()
        a,t,v=s["action"],s["target"],s["value"]
        if (a not in _NAMES or not clean(t,80) or not clean(v,240)
                or (not t and a not in {"search","next","scroll","read"}) or (a=="scroll" and t)
                or (bool(v)!=(a in {"search","fill","select","check","scroll"}))
                or (a=="check" and v not in {"true","false"}) or (a=="scroll" and v not in {"down","up"})
                or (a in {"click","next"} and _SEND.search(t))
                or (a=="submit" and (i!=len(steps)-1 or not _SUBMIT.fullmatch(t)))):
            raise ValueError()
        if seen["upload"] and a in {"download","read"}:
            raise ValueError("请先读取或下载资料，再上传文件。上传后不再回传网页内容。")
        if a in seen:
            seen[a]+=1
            if seen[a]>10:
                raise ValueError()


def target(page,step):
    # Accessible names, never interpolated selectors. Ambiguous matches are rejected.
    a,t=step["action"],step["target"]
    if a=="scroll" or (a=="read" and not t):
        return page.locator("body")
    if a=="wait":
        return page.get_by_text(t,exact=True)
    if a=="read":
        region=page.get_by_role("region",name=t,exact=True)
        for role in ("table","list","tabpanel"):
            region=region.or_(page.get_by_role(role,name=t,exact=True))
        return region
    if a in {"click","next","download","submit"}:
        t=t or "下一页"
        widget=page.get_by_role("button",name=t,exact=True).or_(page.get_by_role("link",name=t,exact=True))
        if a=="click":
            widget=widget.or_(page.get_by_role("tab",name=t,exact=True)).or_(
                page.get_by_role("menuitem",name=t,exact=True))
        return widget
    if not t:
        return page.get_by_role("searchbox").or_(page.get_by_placeholder(_SEARCH)).or_(
            page.get_by_role("textbox",name=_SEARCH))
    widget=page.get_by_label(t,exact=True).or_(page.get_by_placeholder(t,exact=True))
    if a=="select":
        widget=widget.or_(page.get_by_role("combobox",name=t,exact=True))
    return widget


_META=r"""el=>{
    if (!el.isConnected || !el.checkVisibility({opacityProperty:true,visibilityProperty:true})
        || el.closest('[inert],[aria-hidden=true],[hidden],[aria-disabled=true],[contenteditable]')
        || el.disabled || el.readOnly || el.formTarget || el.target && el.target!=='_self'
        || document.querySelector('input[type=password],input[autocomplete=one-time-code],iframe,object,embed')
        || el.hasAttribute('formnovalidate')) return null;
    const tag=el.tagName.toLowerCase();
    return {tag,type:el.type||'',role:el.getAttribute('role')||'',href:el.href||'',
        name:el.name||'',form:!!el.form,action:el.form?.action||'',hint:el.autocomplete||'',
        placeholder:el.placeholder||'',multiple:!!el.multiple,checked:!!el.checked,
        label:el.getAttribute('aria-label')||el.labels?.[0]?.innerText?.trim().replace(/\s+/g,' ')||'',
        caption:tag==='a'||tag==='button' ? el.innerText.trim() : '',
        value:el.type==='file'?el.files.length:(el.value||'')};
}"""
_FORM=r"""async (button,managed)=>{
    const form=button.form;
    if (!form || !form.contains(button) || form.noValidate || form.target || button.formNoValidate ||
        (!managed && (form.method!=='post' || button.type!=='submit')) ||
        (managed && form.getAttribute('action') && form.action!==managed) ||
        ['formmethod','formaction','formtarget','formenctype'].some(x=>button.hasAttribute(x)) ||
        form.elements.length>40 || !form.matches(':valid')) return null;
    const rows=[];
    for (const el of form.elements) {
        if (el.disabled || (el.type==='submit' && el!==button) || el.type==='button') continue;
        if (el===button && !el.name) continue;
        if (!el.name || !form.contains(el) || el.hasAttribute('dirname') ||
            !['text','textarea','number','date','select-one','checkbox','radio','hidden','file','submit'].includes(el.type)) return null;
        if ((el.type==='radio' || (!managed && el.type==='checkbox')) && !el.checked) continue;
        let value=managed && el.type==='checkbox' ? String(el.checked) : el.value, label=el.getAttribute('aria-label')||el.labels?.[0]?.innerText.trim().replace(/\s+/g,' ')||el.name;
        if (el.type==='hidden') {
            if (!/^(?:(?:record|project|report|item|row|task)[_-]?)?(?:id|version)$/i.test(el.name)) {
                const hash=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(value));
                value=Array.from(new Uint8Array(hash),x=>x.toString(16).padStart(2,'0')).join('');
            }
        } else if (!el.checkVisibility({opacityProperty:true,visibilityProperty:true})) return null;
        if (el.type==='file') {
            if (!el.files.length || el.files.length>10) return null;
            value=Array.from(el.files,f=>f.name);
        }
        rows.push({name:el.name,value,label,type:el.type});
    }
    return {url:managed||form.action,declared:form.action,method:form.method,rows,summary:form.innerText};
}"""
_READ_REGION=_EXTRACT.replace("url =>","(root,url) =>").replace(
    "const root = document.querySelector('main,[role=main],article') || document.body;","")


def managed_submit(entry):
    # Only a workstation administrator supplies a JSON POST target. The browser
    # cannot infer an endpoint by watching / cancelling a speculative submission.
    targets=[s["crewSubmitPath"] for s in sites().values()
             if isinstance(s,dict) and s.get("url")==entry and "crewSubmitPath" in s]
    if not targets:
        return None
    if (len(targets)!=1 or type(targets[0]) is not str or
            not re.fullmatch(r"/[a-zA-Z0-9_./~-]{1,219}",targets[0])):
        raise ValueError()
    dest="https://"+urlsplit(entry).netloc+targets[0]
    url_parts(dest,entry)
    return dest


def review_form(form,url,upload,managed=None):
    if not form or not form["rows"] or len(form["summary"])>1600 or RISK.search(form["summary"]):
        raise ValueError()
    dest=form["url"]
    if managed and dest!=managed:
        raise ValueError()
    parts=url_parts(dest,url)
    if (len(dest)>320 or parts.fragment or parts.query or
            re.search(r"(?i)(?:/|^)(delete|publish|sign|send|cancel|destroy|clear|invite|confirm)(?:[/.]|$)",parts.path)):
        raise ValueError()
    fields,lines={},[]
    for r in form["rows"]:
        name,value,label=r["name"],r["value"],r["label"]
        field_name=name.removesuffix("[]") if r["type"]=="file" else name
        if name in fields or not _LABEL.fullmatch(field_name):
            raise ValueError()
        if r["type"]=="hidden":
            if _CSRF.fullmatch(name) and re.fullmatch("[a-f0-9]{64}",value):
                fields[name]=(value,True)
                continue
            if (not re.fullmatch("(?i)(?:(?:record|project|report|item|row|task)[_-]?)?(?:id|version)",name)
                    or not re.fullmatch("[a-zA-Z0-9_-]{1,48}",value)):
                raise ValueError()
            label="隐藏字段 "+name
        if not clean(name,64) or not clean(label,120):
            raise ValueError()
        if r["type"]=="file":
            if (managed or not upload or not upload.get(name) or not isinstance(value,list)
                    or tuple(value)!=tuple(f.name for f in upload[name]) or not all(clean(v,120) for v in value)):
                raise ValueError()
            fields[name]=(tuple(value),True)
            lines.append(f"{label} ({name}) = "+", ".join(value))
            continue
        if not clean(value,240):
            raise ValueError()
        lines.append(f"{label} ({name}) = {value}")
        if managed and r["type"]=="checkbox":
            if value not in {"true","false"}:
                raise ValueError()
            fields[name]=(value=="true",True)
        else:
            fields[name]=({value},True)
    if upload and set(upload)!={r["name"] for r in form["rows"] if r["type"]=="file"}:
        raise ValueError()
    if not lines or sum(map(len,lines))>1000:
        raise ValueError()
    return fields,lines


def check_meta(meta,step,url):
    if not meta:
        raise ValueError()
    a=step["action"]
    tag,kind=meta["tag"],meta["type"]
    if a in {"read","wait","scroll"}:
        return
    if (meta["hint"] not in {"","off","on"} or any(not clean(meta[k],180) for k in ("name","caption","label"))
            or (a in {"click","next"} and (_SEND.search(meta["caption"]) or kind=="submit" and meta["form"]))):
        raise ValueError()
    if meta["action"]:
        url_parts(meta["action"],url)
    if meta["href"]:
        path=url_parts(meta["href"],url).path
        if a!="download" and _WRITE.search(path):
            raise ValueError()
    if (a=="search" and kind=="text" and not _SEARCH.search(
            " ".join((meta["label"],meta["name"],step["target"],meta["placeholder"])))):
        raise ValueError()
    if (a=="search" and kind not in {"text","search"} or a=="fill" and kind not in {"text","textarea","date","number"}
            or a=="select" and kind!="select-one" and meta["role"]!="combobox"
            or a=="check" and kind!="checkbox" or a=="upload" and (kind!="file" or meta["value"])
            or a=="submit" and (kind not in {"submit","button"} or not meta["form"])
            or a in {"click","next","download"} and tag in {"form","iframe","input"} and kind!="button"):
        raise ValueError()


class Interaction:
    def __init__(self,desktop,browsers,jobs):
        self.desktop=desktop
        self.browsers=browsers
        self.jobs=jobs
        self.active=False
        self.timer=None
        self.stack=None
        self.working=False

    async def close(self):
        self.active=False
        self.clear_timer()
        stack,self.stack=self.stack,None
        if stack:
            await stack.aclose()
        self.plan=self.gate=self.form=self.upload=self.page=self.signed=None
        self.transfers=self.pending=None
        self.locator=self.handle=self.meta=self.body=self.nonce=None
        self.step=self.fields=self.last=self.url=self.result=self.managed=None

    def clear_timer(self):
        timer,self.timer=self.timer,None
        if timer and timer is not asyncio.current_task():
            timer.cancel()

    def arm(self,seconds=15):
        async def expire():
            await asyncio.sleep(seconds)
            if self.active and self.timer is asyncio.current_task():
                await self.close()
        self.deadline=time.monotonic()+seconds
        self.timer=asyncio.create_task(expire())
        self.jobs[self.timer]=self.stack
        self.timer.add_done_callback(self.jobs.pop)

    def valid(self):
        return (self.active and not self.page.is_closed() and not self.gate.bad and
                (self.signed is None or self.signed.valid()) and
                all(self.desktop.get(k)==self.body[k] for k in ("device","tenant","owner")))

    def current(self):
        if not self.valid():
            raise ValueError()
        parts=url_parts(self.page.url,self.body["url"])
        if parts.query and not _lookup(_pairs(parts.query),self.terms()):
            raise ValueError()
        return self.page.url

    def terms(self):
        return {s["value"] for s in self.plan[:self.index+1] if s["action"] in {"search","select"}}

    async def open(self,body):
        self.body=copy.deepcopy({k:v for k,v in body.items() if k not in ("steps","stepIndex")})
        self.plan=copy.deepcopy(body["steps"])
        self.index=0
        self.nonce=self.upload=self.signed=None
        self.transfers=Transfers()
        self.reviewed=False
        self.stack=AsyncExitStack()
        main={k:body[k] for k in BASE}
        self.result,session,parts=await self.stack.enter_async_context(
            approved_origin(main,self.desktop,self.browsers,interactive=True))
        url=body["url"]
        if session:
            self.signed=SignedForm(self.browsers,self.result)
            if not self.signed.valid():
                raise ValueError()
            session.page.on("framenavigated",self.signed.navigated)
            self.stack.callback(session.page.remove_listener,"framenavigated",self.signed.navigated)
        consume(body)
        context=session.page.context if session else await self.stack.enter_async_context(
            fresh_context(url,parts,scripts=True))
        self.page=await context.new_page()
        self.stack.push_async_callback(self.page.close)
        self.active=True
        self.gate=Gate(self.page,url,self.valid)
        await self.gate.attach()
        response=await self.page.goto(url,timeout=15000,wait_until="domcontentloaded")
        if (not response or not response.ok or response.url!=url.partition("#")[0]
                or self.current()!=url or not self.gate.opened or
                response.headers.get("content-type","").lower().split(";")[0].strip()!="text/html"):
            raise ValueError()
        self.last=url

    async def approve(self):
        a=self.step["action"]
        routine_next=a=="next" and self.step["target"].lower() in {"","下一页","下页","next","next page","›",">"}
        if a not in {"fill","click","select","check","next"} or routine_next or self.reviewed:
            return
        content=["请求在本人浏览器执行以下步骤，网站可收到输入。提交与文件上传将再次单独确认。",self.url]
        rows=[f"{n+1}. {_NAMES[s['action']]}   {s['target']}   {s['value']}" for n,s in enumerate(self.plan)]
        once=sum(map(len,rows))>500
        content.extend([rows[self.index]] if once else rows)
        if len(self.url)>300 or not await native_confirm("\n".join(content),"允许操作"):
            raise ValueError()
        self.reviewed=not once

    async def unchanged(self):
        if not self.valid() or self.url!=self.page.url:
            return False
        if self.step["action"] in {"read","wait","scroll"}:
            return await self.locator.is_visible()
        return (await self.locator.count()==1 and
                await self.locator.evaluate("(node,prev)=>node===prev",self.handle,timeout=3000) and
                self.meta==await self.handle.evaluate(_META) and
                (not self.form or (self.managed==managed_submit(self.body["url"]) and
                                   self.form==await self.handle.evaluate(_FORM,self.managed))) and
                self.valid() and self.url==self.page.url)

    async def prepare(self,body):
        if self.working:
            raise ValueError()
        self.working=True
        try:
            if (set(body)!=BASE|{"operationId","tool","steps","stepIndex"} or
                    body["tool"]!="BROWSER_INTERACT" or type(body["stepIndex"]) is not int or
                    not isinstance(body["operationId"],str) or not re.fullmatch("[a-zA-Z0-9_-]{1,96}",body["operationId"])):
                raise ValueError()
            validate_steps(body["steps"])
            entry_parts({k:body[k] for k in BASE},self.desktop)
            if not self.active:
                if body["stepIndex"]!=0:
                    raise ValueError()
                await self.open(body)
            elif (self.nonce or time.monotonic()>=self.deadline or
                  body!=dict(self.body,steps=self.plan,stepIndex=self.index)):
                raise ValueError()
            self.clear_timer()
            self.url=self.current()
            if self.url!=self.last:
                raise ValueError()
            self.step=self.plan[self.index]
            self.locator=target(self.page,self.step)
            await self.page.bring_to_front()
            action=self.step["action"]
            if action=="read" and self.step["target"] and not await self.locator.count():
                self.locator=self.page.get_by_text(self.step["target"],exact=True)
            await self.locator.wait_for(state="visible",timeout=15000 if action=="wait" else 6000)
            self.handle=await self.locator.element_handle(timeout=2000)
            self.meta=await self.handle.evaluate(_META)
            check_meta(self.meta,self.step,self.url)
            self.form=None
            await self.approve()
            await self.review_sensitive(action)
            if not await self.unchanged():
                raise ValueError()
            self.nonce=secrets.token_urlsafe(32)
            self.arm()
            return dict(self.result,nonce=self.nonce,tool=body["tool"],operationId=body["operationId"],stepIndex=self.index)
        except BaseException:
            await self.close()
            raise
        finally:
            self.working=False

    async def review_sensitive(self,action,remaining_files=None):
        if action=="submit":
            self.managed=managed_submit(self.body["url"])
            if self.managed and self.upload:
                raise ValueError()
            self.form=await self.handle.evaluate(_FORM,self.managed)
            self.fields,lines=review_form(self.form,self.url,self.upload,self.managed)
            title="请核对本人一次性提交，取消或超时不会提交。\n"+self.step["target"]+" · "
            title+=("JSON POST " if self.managed else "POST ")+self.form["url"]
            if not await native_confirm(title+"\n\n"+"\n".join(lines)):
                raise ValueError()
        if action=="upload":
            self.pending=await self.transfers.choose(self.url,self.meta["name"],self.meta["multiple"],
                                                     lambda text:native_confirm(text,"确认上传"),remaining_files)
            self.stack.callback(self.pending.close)

    async def submit(self):
        dest=self.form["url"]
        self.gate.begin("submit",set(),self.fields,dest,self.upload,managed=bool(self.managed))
        timeout=75000 if self.upload else 25000
        async with self.page.expect_response(lambda r:r.request.method=="POST" and r.url==dest,timeout=timeout) as posted:
            await self.handle.click(timeout=5000,no_wait_after=True)
        response=await posted.value
        if (not self.gate.posted or not response.ok or response.request.redirected_from or
                response.request.frame!=self.page.main_frame):
            raise ValueError()
        if response.status!=204:
            if (response.headers.get("content-type","").split(";")[0].strip().lower()!="application/json"
                    or not 0<int(response.headers.get("content-length","0"))<=4096
                    or response.headers.get("content-encoding")):
                raise ValueError()
            ack=await response.json()
            if not isinstance(ack,dict) or ack.get("success") is not True:
                raise ValueError()
        return "本人已在本机确认提交表单，目标网站已返回成功回执。"

    async def perform(self):
        a,v=self.step["action"],self.step["value"]
        if a=="submit":
            return await self.submit()
        self.gate.begin(a,self.terms(),destination=self.meta["href"].partition("#")[0])
        el=self.handle
        if a=="read":
            text=(await el.evaluate(_READ_REGION,self.url) if self.step["target"] else
                  await isolated(self.page,_EXTRACT,self.url))
            if (not isinstance(text,str) or not text.strip() or len(text.encode("utf-16-le"))>8000 or _SECRET.search(text)):
                raise ValueError()
            return text
        if a=="download":
            dest=self.meta["href"]
            ext=urlsplit(dest).path.rsplit(".",1)[-1].lower()
            try:
                if dest and ext in {"xlsx","csv","pdf","docx","pptx"}:
                    return await download_link(self.page,dest,ext,None,self.unchanged,transfers=self.transfers)
                self.gate.begin("download",set(),destination=dest,download_document=True)
                return await download_button(self.page,self.locator,self.url,self.unchanged,transfers=self.transfers)
            finally:
                self.gate.begin("",set())
        if a=="upload":
            receipt=await upload_file(self.page,self.locator,self.url,self.pending,self.unchanged)
            self.upload=self.transfers.uploads
            return receipt
        if a in {"click","next"}:
            await el.click(timeout=5000)
        if a=="scroll":
            await self.page.mouse.wheel(0,600 if v=="down" else -600)
        if a=="check":
            await el.set_checked(v=="true",timeout=5000)
            if await el.is_checked()!=(v=="true"):
                raise ValueError()
        if a in {"search","fill"}:
            await el.fill(v,timeout=5000)
            if await el.input_value()!=v:
                raise ValueError()
            if a=="search":
                await el.press("Enter",timeout=5000)
        if a=="select":
            if self.meta["type"]=="select-one":
                option=self.locator.get_by_role("option",name=v,exact=True,include_hidden=True)
                await option.wait_for(state="attached",timeout=5000)
                selected=await el.select_option(label=v,timeout=5000)
                if not selected or await el.input_value()!=selected[0]:
                    raise ValueError()
            else:
                await el.click(timeout=5000)
                await self.page.get_by_role("option",name=v,exact=True).click(timeout=5000)
        return "本人浏览器已执行“"+_NAMES[a]+"”步骤。"

    async def preview(self):
        # Freeze the last prefill without giving the still-visible tab another request.
        # Keep the existing desktop lock until the employee closes it or the lease ends.
        page,signed=self.page,self.signed
        self.gate.valid=lambda:False
        await self.gate.cdp.send("Emulation.setScriptExecutionDisabled",{"value":True})
        await self.gate.cdp.send("Page.stopLoading")
        if page.is_closed() or page.url!=self.last or signed and not signed.valid():
            raise ValueError()
        held=self.stack.pop_all()
        async def retire():
            try:
                async with asyncio.timeout(30):
                    while not page.is_closed() and (not signed or signed.valid()):
                        await asyncio.sleep(.15)
            except TimeoutError:
                pass
            finally:
                await held.aclose()
        job=asyncio.create_task(retire())
        self.jobs[job]=held
        job.add_done_callback(self.jobs.pop)

    async def complete(self,body):
        if self.working:
            raise ValueError()
        self.working=True
        try:
            if (not self.active or not self.nonce or time.monotonic()>=self.deadline or
                    type(body.get("stepIndex")) is not int or body!=dict(self.body,nonce=self.nonce,stepIndex=self.index)):
                raise ValueError()
            self.clear_timer()
            self.nonce=None
            if not await self.unchanged():
                raise ValueError()
            text=await self.perform()
            await asyncio.sleep(.15)
            self.last=self.current()
            if self.step["action"] not in {"click","next","search","submit"} and self.last!=self.url:
                raise ValueError()
            self.gate.begin("",set())
            if self.index==len(self.plan)-1 and self.step["action"] in {"fill","select","check"}:
                await self.preview()
                text="仅预填，未提交。本机可核对 30 秒。"
            if self.gate.blocked:
                note="已拦截网页尝试的未授权写入（如自动保存）。"
                if len((text+note).encode("utf-16-le"))<=8000:
                    text+=note
                    self.gate.blocked=False
            reply=dict(self.result,operationId=body["operationId"],tool=body["tool"],stepIndex=self.index,text=text)
            self.index+=1
            if self.index==len(self.plan):
                await self.close()
            else:
                await self.handle.dispose()
                self.arm()
            return reply
        except BaseException:
            await self.close()
            raise
        finally:
            self.working=False

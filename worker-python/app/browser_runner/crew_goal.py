"""Live, owner-scoped browser observations for an AI member.

The planner receives display text and short-lived choices only. Selectors, handles,
URLs, existing inputs and attachment bytes belong to this desktop process.
"""
import asyncio
from contextlib import suppress
from dataclasses import dataclass
import re
import secrets
import time
import unicodedata
from urllib.parse import urlsplit

from .crew_actions import BASE, isolated, native_confirm, safe
from .crew_dynamic import Interaction, _META, _NAMES, _SEARCH, _SUBMIT, _SEND, check_meta, clean, validate_steps
from .crew_dynamic_gate import entry_parts
from .crew_read import _EXTRACT
from .crew_transfer import MAX_FILES, MAX_TOTAL


_TOOL="BROWSER_GOAL"
_BASE=BASE|{"operationId","tool","stepIndex"}
_DOWNLOAD=re.compile(r"(?i)下载|导出|\b(?:download|export)\b|\.(?:pdf|xls[x]?|docx|pptx|csv)$")
_NEXT=re.compile(r"(?i)下一页|下页|next(?: page)?|›|»")
_PERSONAL=re.compile(r"(?i)(?:\w+@[\w.-]+\.|银行卡|手机号|身份证|护照|工资|薪资|住址|个人电话|工号|"
                     r"\d{11}|(?:https?|javascript|file|data|blob):|www\.|(?:[a-z]:)?[\\/][\w.-]+[\\/]|"
                     r"gh[pousr]_|github_pat_|sk-[a-z0-9]{12}|(?:session|refresh|csrf|auth|access|key)[_-]?(?:id|token|key)"
                     r"|绝密|禁止外传|仅限本人|私钥|\b(?:token|csrf|xsrf|otp|sessionid|private[_-]?key)\b|(?:^|\s)[/\\][\w.-]+|[A-Za-z0-9_-]{48,}"
                     r"|ignore (?:all |the )?(?:prior|previous)|system prompt|忽略.{0,8}指令|系统提示|[<>{}]|[\x00-\x08])")

# Inspect in Chromium's isolated world. No page-provided JavaScript, data-* IDs,
# arbitrary CSS, innerHTML, form values, storage, screenshots or token fields are exported.
_SELECTOR=("button,a[href],input:not([type=hidden]),textarea,select,[role=button],[role=menuitem],"
           "[role=combobox],[role=tab],[role=link]")
_WIDGETS=r"""({url,index})=>{
    if (location.href!==url || !document.body || document.querySelector(
        'input[type=password],input[autocomplete*=password i],input[autocomplete*=one-time-code i],'+
        'input[autocomplete^="cc-" i],input[type=email],input[type=tel],iframe,object,embed,[contenteditable=true]')) return null;
    for (const input of document.querySelectorAll('input:not([type=hidden]),textarea')) {
        if (!input.checkVisibility()) continue;
        const identity=[input.name,input.placeholder,input.getAttribute('aria-label'),input.autocomplete].join(' ');
        if (/密码|验证码|口令|个人密钥|身份证|银行卡|password|passcode|one.time.code|captcha|access.?token|\botp\b/i.test(identity))
            return null;
    }
    const inspect=INSPECT_META;
    const controls=document.querySelectorAll('SELECTOR');
    const compact=s=>(s||'').trim().replace(/\s+/g,' ').slice(0,181);
    const shown=el=>el?.checkVisibility({opacityProperty:true,visibilityProperty:true}) &&
        !el.closest('[hidden],[aria-hidden=true],[inert]') && el.getBoundingClientRect().width>0 &&
        el.getBoundingClientRect().height>0;
    function labelText(label) {
        if (!shown(label)) return '';
        const nodes=Array.from(label.childNodes).filter(n=>n.nodeType===Node.TEXT_NODE);
        return compact(nodes.map(n=>n.textContent).join(' ')).replace(/[:：*]+$/,'').trim();
    }
    const next=[], later=[];
    const marker=document.querySelector('[aria-current=page], [role=navigation] [aria-current=true]');
    const pagination=shown(marker)?compact(marker.innerText):'';
    const limit=index<0?Math.min(controls.length,3000):Math.min(controls.length,index+1);
    for(let i=Math.max(index,0);i<limit;i++){
        const el=controls[i];
        if (!shown(el)) continue;
        const rect=el.getBoundingClientRect();
        if (rect.right<=0 || rect.bottom+scrollY<=0) continue;
        const visible=rect.bottom>0 && rect.top<innerHeight && rect.left<innerWidth;
        if (!visible && later.length>=75) continue;
        const meta=inspect(el);
        if (!meta || typeof meta.value==='string' && meta.value.length>240 ||
            Object.values(meta).some(x=>typeof x==='string' && x.length>1600)) continue;
        const labelled=(el.getAttribute('aria-labelledby')||'').split(/\s+/).slice(0,4)
          .map(id=>document.getElementById(id)).filter(shown).map(e=>e.innerText).join(' ');
        const ownText=el.type || meta.role==='combobox'?'':el.innerText;
        const label=compact(el.getAttribute('aria-label')||labelled||labelText(el.labels?.[0])||
           meta.placeholder||meta.caption||el.title||ownText||meta.name);
        const row=el.closest('tr,[role=row],li,[role=listitem]');
        const context=row && !row.querySelector('input,textarea,select,form')
            ?compact(row.innerText).slice(0,72):'';
        const choices=meta.type==='select-one' ? Array.from(el.options).slice(0,100)
             .filter(o=>!o.disabled && !o.hidden && !o.parentElement.disabled).map(o=>compact(o.label)) : [];
        const record={index:i,meta,label,context,choices,pagination};
        if (visible) next.push(record); else later.push(record);
        if (next.length>=100) break;
    }
    const scroll=[];
    if (scrollY>1) scroll.push('up');
    if (scrollY+innerHeight<document.documentElement.scrollHeight-1) scroll.push('down');
    return {controls:next.concat(later),scroll};
}""".replace("INSPECT_META",_META).replace("SELECTOR",_SELECTOR)

# Read the current viewport, retaining table separators. Discard form controls,
# links' destinations, out-of-view text, hidden regions and overlong rows.
_VIEW=(_EXTRACT.replace("head,script,","head,a,script,").replace("rect.bottom + scrollY <= 0","rect.bottom <= 0 || rect.top >= innerHeight || rect.left >= innerWidth")
       .replace("if (size > 4000) return '';","if (size > 6500) break;"))


def excerpt(text):
    if not isinstance(text,str):
        raise ValueError()
    lines=[]
    remaining=3000
    for line in text.splitlines():
        line=" ".join(line.split()).strip()
        if not line or not safe(line,3000) or _PERSONAL.search(unicodedata.normalize("NFKC",line)):
            continue
        units=len(line.encode("utf-16-le"))//2
        if units<=remaining:
            lines.append(line)
            remaining-=units+1
    return "\n".join(lines)


def describe(raw,url):
    """Derive a single permitted verb from the actual widget, never from the model."""
    m=raw["meta"]
    kind=m["type"]
    label=raw["label"]
    options=[]
    if kind in {"search","text"} and (kind=="search" or _SEARCH.search(label+" "+m["name"])):
        action="search"
        label=label or "搜索"
    elif m["role"]=="combobox" or kind=="select-one":
        action="select"
        options=list(dict.fromkeys(s for s in raw["choices"] if s and clean(s,120) and not _PERSONAL.search(s)))[:40]
        if kind=="select-one" and not options:
            raise ValueError()
    elif kind in {"text","textarea","number","date"}:
        action="fill"
    elif kind=="checkbox":
        action="check"
        options=["false" if m["checked"] else "true"]
    elif kind=="file":
        action="upload"
    elif _SUBMIT.fullmatch(label) and m["form"]:
        action="submit"
    elif _DOWNLOAD.search(label) or _DOWNLOAD.search(urlsplit(m["href"]).path):
        action="download"
    elif _NEXT.fullmatch(label):
        action="next"
    elif m["tag"] in {"a","button"} or m["role"] in {"tab","menuitem","button","link"}:
        action="click"
    else:
        raise ValueError()
    if (not label or not clean(label,80) or _PERSONAL.search(label)
            or action=="click" and _SEND.search(label)):
        raise ValueError()
    check_meta(m,{"action":action,"target":label},url)
    context=raw["context"]
    display=label
    if context and context!=label and clean(context,72) and not _PERSONAL.search(context):
        extra=label+" · "+context
        if clean(extra,120):
            display=extra
    return action,label,display,options


def validate_request(body):
    if (type(body) is not dict or set(body)!=_BASE|{"permissions","choice"} or body["tool"]!=_TOOL
            or type(body["stepIndex"]) is not int or not 0<=body["stepIndex"]<128
            or type(body["operationId"]) is not str or not re.fullmatch("[a-zA-Z0-9_-]{1,96}",body["operationId"])):
        raise ValueError()
    allowed=body["permissions"]
    if (type(allowed) is not list or len(allowed)>len(_NAMES) or "read" not in allowed
            or any(type(verb) is not str or verb not in _NAMES for verb in allowed)
            or allowed!=sorted(set(allowed))):
        raise ValueError()
    choice=body["choice"]
    if (type(choice) is not dict or set(choice) not in ({"id","value"},{"id","value","review"},{"id","value","remainingFiles"})
            or type(choice["id"]) is not str
            or "remainingFiles" in choice and (type(choice["remainingFiles"]) is not int
                    or not 1<=choice["remainingFiles"]<=10 or choice["id"] in {"start","finish","cancel"})
            or "review" in choice and (choice["review"] is not True or choice["id"] in {"start","finish","cancel"})
            or not re.fullmatch("start|finish|cancel|[a-zA-Z0-9_-]{8,64}",choice["id"]) or not clean(choice["value"],240)
            or choice["id"] in {"start","finish","cancel"} and choice["value"]
            or (choice["id"]=="start")!=(body["stepIndex"]==0)):
        raise ValueError()


@dataclass(repr=False)
class Candidate:
    action:str
    target:str
    label:str
    options:list
    widget:dict|None=None
    locator:object=None
    handle:object=None

    def public(self,identifier):
        return dict(id=identifier,action=self.action,label=self.label,options=self.options)


class Goal(Interaction):
    """A one-operation, one-origin, single-flight desktop loop with one-use choices."""

    async def close(self):
        await super().close()
        self.candidates={}
        self.permissions=self.selected=None
        self.downloaded=set()
        self.form_controls=set()
        self.edited=False

    async def inspect(self,index=-1):
        data=await isolated(self.page,_WIDGETS,dict(url=self.current(),index=index))
        if not data:
            raise ValueError()
        return data

    def download_key(self,item):
        # Direct links identify the file, even if listed twice. Button names may repeat across rows.
        m=item.widget["meta"]
        return (self.page.url,m["href"] or (item.label,item.widget["context"],item.widget["index"],
                                           item.widget["pagination"]))

    async def observe(self):
        from playwright.async_api import Error as BrowserError

        url=self.current()
        # Once file bytes are visible to a website it can echo them in any text,
        # including a button or option. Only pre-observed form vocabulary survives.
        released=bool(self.transfers.upload_count)
        if not released:
            self.form_controls.clear()
        text="" if released else excerpt(await isolated(self.page,_VIEW,url))
        data=await self.inspect()
        self.candidates={}
        def add(item):
            key=secrets.token_urlsafe(12)
            self.candidates[key]=item
        admitted=[]
        for raw in data["controls"]:
            try:
                action,target,label,options=describe(raw,url)
            except ValueError:
                continue
            if action not in self.permissions:
                continue
            signature=(action,target,label,tuple(options))
            if released:
                if action=="submit":
                    label=target  # strict submit vocabulary, never an adjacent row
                elif signature not in self.form_controls:
                    continue
            elif action in {"fill","check","select","upload"}:
                self.form_controls.add(signature)
            candidate=Candidate(action,target,label,options,raw)
            if action=="download":
                if self.download_key(candidate) in self.downloaded:
                    continue
                try:
                    self.transfers.remaining_download()
                except ValueError:
                    continue
            if action=="upload" and (raw["meta"]["name"] in self.transfers.uploads
                                     or self.transfers.upload_count>=MAX_FILES or self.transfers.upload_bytes>=MAX_TOTAL):
                continue
            candidate.locator=self.page.locator(_SELECTOR).nth(raw["index"])
            admitted.append(candidate)
            if len(admitted)>=58:
                break

        async def bind(item):
            # Bind to the actual live element, not a page ID or even a stable CSS path.
            with suppress(BrowserError):
                item.handle=await item.locator.element_handle(timeout=1200)
                if item.handle and item.widget["meta"]==await item.handle.evaluate(_META):
                    return True
                if item.handle:
                    await item.handle.dispose()
            return False
        flags=await asyncio.gather(*(bind(item) for item in admitted))
        for item,ok in zip(admitted,flags):
            if ok:
                add(item)
        if data["scroll"] and "scroll" in self.permissions:
            add(Candidate("scroll","","滚动页面",data["scroll"]))
        if "wait" in self.permissions:
            add(Candidate("wait","等待","等待页面更新",[]))
        if self.current()!=url:
            raise ValueError()
        self.last=url
        return text,[item.public(key) for key,item in self.candidates.items()]

    async def unchanged(self):
        from playwright.async_api import Error as BrowserError

        if not self.valid() or self.url!=self.page.url:
            return False
        if not self.selected or not self.selected.widget:
            return True
        # Rebind neither by coordinates nor by matching a replacement node with the same label.
        try:
            data=await self.inspect(self.selected.widget["index"])
            return data["controls"]==[self.selected.widget] and await super().unchanged()
        except BrowserError:
            if self.valid():
                return False
            raise

    async def choose(self,choice):
        identifier,value=choice["id"],choice["value"]
        self.selected=self.form=self.step=None
        self.stale=self.approved=False
        self.url=self.current()
        self.before=self.transfers.upload_count+self.transfers.download_count
        if identifier in {"start","finish","cancel"}:
            self.kind=identifier
            return
        if identifier not in self.candidates:
            raise ValueError()
        item=self.selected=self.candidates[identifier]
        self.kind=action=item.action
        if (action not in self.permissions or item.options and value not in item.options
                or "remainingFiles" in choice and action!="upload" or "review" in choice and action!="fill"):
            raise ValueError()
        self.step={"action":action,"target":item.target,"value":value}
        validate_steps([self.step])
        self.locator,self.handle=item.locator,item.handle
        self.meta=item.widget["meta"] if item.widget else None
        if self.url!=self.last or not await self.unchanged():
            self.stale=True
            return
        # Auxiliary writes are blocked by the request gate even for a form with autosave.
        # The review flag can only *request* a local prompt. A non-literal draft may
        # be entered only after the employee sees the exact target and wording.
        if action=="fill":
            overwrite=bool(self.meta["value"] and self.meta["value"]!=value)
            draft=choice.get("review",False)
            if overwrite or draft:
                reason="请核对 AI 拟写的内容。" if draft else ""
                if overwrite:
                    reason+="将覆盖已有内容。"
                prompt=(f"{reason}网站将能读取填写内容，提交仍需另行确认。\n"
                        f"目标页面：{self.url}\n字段：{item.label}\n填写内容：{value}")
                if len(self.url)>300 or not await native_confirm(prompt,"确认填写" if draft else "允许覆盖"):
                    raise ValueError()
                self.approved=True
        if action in {"upload","submit"}:
            await self.review_sensitive(action,choice.get("remainingFiles"))
            self.approved=True
        if self.approved and not await self.unchanged():
            raise ValueError()

    async def prepare(self,body):
        if self.working:
            raise ValueError()
        self.working=True
        try:
            validate_request(body)
            entry_parts({k:body[k] for k in BASE},self.desktop)
            base={k:body[k] for k in _BASE}
            if not self.active:
                if body["stepIndex"]!=0:
                    raise ValueError()
                self.permissions=body["permissions"].copy()
                self.candidates={}
                self.downloaded=set()
                self.form_controls=set()
                self.edited=False
                await self.open(dict(base,steps=[]))
            elif (self.nonce or time.monotonic()>=self.deadline or body["permissions"]!=self.permissions or
                  base!=dict(self.body,stepIndex=self.index)):
                raise ValueError()
            self.clear_timer()
            await self.choose(body["choice"])
            self.nonce=secrets.token_urlsafe(32)
            self.arm()
            return dict(self.result,nonce=self.nonce,tool=_TOOL,operationId=body["operationId"],stepIndex=self.index)
        except BaseException:
            await self.close()
            raise
        finally:
            self.working=False

    async def enact(self):
        """Only benign stale/no-match failures can be returned to the planner for recovery."""
        from playwright.async_api import TimeoutError as BrowserTimeout

        action=self.kind
        if action=="cancel":
            return "cancelled",""
        if action=="finish":
            if self.edited and self.current()==self.last:
                await self.preview()
            return "finished",""
        if action=="start":
            return "ok",""
        if self.stale or not await self.unchanged():
            if self.approved:
                raise ValueError()
            return "stale",""
        self.plan.append(self.step)
        if action=="wait":
            await asyncio.sleep(.9)
            return "ok",""
        if action=="scroll":
            self.gate.begin("scroll",self.terms())
            await self.page.mouse.wheel(0,600 if self.step["value"]=="down" else -600)
            return "ok",""
        try:
            text=await self.perform()
        except BrowserTimeout:
            if action in {"next","click","select","search"} and self.valid() and self.url==self.page.url:
                return "blocked",""
            raise
        if action in {"fill","check","select"}:
            self.edited=True
        if action=="submit":
            return "submitted",""
        if action=="download":
            self.downloaded.add(self.download_key(self.selected))
            return "ok",excerpt(text) or "文件已保存到本人电脑，无可安全提供的摘录。"
        return "ok",""

    async def complete(self,body):
        if self.working:
            raise ValueError()
        self.working=True
        try:
            if (not self.active or not self.nonce or time.monotonic()>=self.deadline or
                    type(body.get("stepIndex")) is not int or body!=dict(self.body,nonce=self.nonce,stepIndex=self.index)
                    or not self.valid()):
                raise ValueError()
            self.clear_timer()
            self.nonce=None
            outcome,evidence=await self.enact()
            files=self.transfers.upload_count+self.transfers.download_count-self.before
            done=outcome in {"finished","submitted","cancelled"}
            text,choices="",[]
            if not done:
                # Let normal debounced queries run. While planning, allow only the existing
                # read-only GET filter terms, never a previously granted write or download.
                await asyncio.sleep(.65 if self.kind in {"search","select"} else .2)
                if (outcome!="stale" and self.kind not in {"click","next","search"} and self.current()!=self.url):
                    raise ValueError()
                self.gate.begin("",self.terms())
                await asyncio.gather(*(c.handle.dispose() for c in self.candidates.values() if c.handle),
                                     return_exceptions=True)
                text,choices=await self.observe()
            elif not self.valid():
                raise ValueError()
            reply=dict(self.result,operationId=body["operationId"],tool=_TOOL,stepIndex=self.index,text=text,
                       actions=choices,outcome=outcome,evidence=evidence,files=files)
            self.index+=1
            if done or self.index>=128:
                await self.close()
            else:
                self.arm(120)
            return reply
        except BaseException:
            await self.close()
            raise
        finally:
            self.working=False

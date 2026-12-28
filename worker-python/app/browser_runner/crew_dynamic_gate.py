"""Local, fail-closed Chromium request gate for employee-approved interactive tabs."""
import base64
from contextlib import suppress
import hashlib
import json
import re
import secrets
import unicodedata
from urllib.parse import urlsplit, unquote, parse_qsl

from .engine import origin
from .crew_files import TYPES

RISK = re.compile(r"(?i)删除|移除|注销|登[录出]|退出|凭证|令牌|密钥|密码|口令|验证码|账号|账户|授权|审批|批准|核准|"
                  r"签[订署名字约]|转账|支付|付款|退款|资金|汇款|打款|下单|采购|报销|银行卡|信用卡|身份证|护照|薪资|"
                  r"发布|分享|邀请|群发|转发|发信|邮件发送|权限|管理员|清空|作废|销毁|同意条款|购买|签批|退订|"
                  r"delete|remove|revoke|approve|auth(?:orize|orization)?(?:\b|_)|password|secret|otp\b|"
                  r"logout|login|sign.?in|sign.?out|credential|token|cookie|admin|grant|publish|invite|share|"
                  r"payment|checkout|billing|transfer|buy\b|purchase|refund|bank|credit|pay\b|signature|erase|withdraw")
_WRITE = re.compile(r"(?i)(?:^|[/_.-])(?:post|send|submit|save|update|create|upload|publish|write|autosave|commit|add|edit|"
                    r"payment|approve|cancel|clear|action|destroy|change|export|download|insert|mutate|activate|"
                    r"disable|enable|deactivate|toggle|unsubscribe|subscribe|archive)(?:[/_.-]|$)")
_LOOKUP = re.compile(r"(?i)/(?:query|lookup|search|list|options|filter|page|suggest)(?:\.json)?/?$")
_READ = re.compile(r"(?i)/(?:api/)?(?:[a-z0-9_-]+/)*(?:read|data|summary|items|results|details?|reports?|"
                   r"rows|dashboard|departments?|categories|metrics)(?:\.json)?/?$")
_NUMBER = re.compile(r"(?i)^(?:page|p|index|pageIndex|size|pageNo|pageSize|limit|offset|start|end|id|v|version|ts|_)$")
_TERM = re.compile(r"(?i)^(?:q|query|keyword|search|filter|text|term|name|searchText|value|queryString|word|category)$")
_RESOURCE = re.compile(r"(?i)\.(?:js|mjs|css|woff2?|ttf|ico|png|gif|svg|jpe?g|webp|avif)$")
_CSRF = re.compile(r"(?i)^_*(?:(?:csrf|xsrf)(?:[_-]?token)?|RequestVerificationToken|authenticity_token)$")


def entry_parts(body,desktop):
    # The HTTP request omits a hash route. Approval, tab and operation still bind the entire URL.
    from .crew_read import validate, _UNSAFE
    url=body["url"]
    if not isinstance(url,str) or len(url)>1024:
        raise ValueError()
    base,sep,route=url.partition("#")
    validate(dict(body,url=base),desktop)
    if sep and (not re.fullmatch(r"/[a-zA-Z0-9_./~-]*",route)
                or "//" in route or {".",".."}.intersection(route.split("/")) or _UNSAFE.search(route)):
        raise ValueError()
    return url_parts(url,url)


def url_parts(raw, entry):
    parts=urlsplit(raw)
    if (len(raw)>1600 or not raw.isascii() or not raw.startswith("https://") or origin(raw)!=origin(entry)
            or parts.username is not None or parts.password is not None or "\\" in raw
            or re.search(r"(?i)%(?:2e|2f|5c|25|00|0a|0d)",parts.path)):
        raise ValueError()
    path=unquote(parts.path,errors="strict")
    if ("//" in path or {"..","."}.intersection(path.split("/")) or not re.fullmatch(r"/[\w./~-]*",path)
            or RISK.search(unicodedata.normalize("NFKC",path)) or len(parts.fragment)>256
            or not re.fullmatch(r"[\w./~-]*",parts.fragment)
            or "//" in parts.fragment or {".",".."}.intersection(parts.fragment.split("/"))
            or RISK.search(unicodedata.normalize("NFKC",parts.fragment))):
        raise ValueError()
    return parts


def _pairs(value):
    pairs=parse_qsl(value,keep_blank_values=True,strict_parsing=True,max_num_fields=40,errors="strict")
    if len(dict(pairs))!=len(pairs):
        raise ValueError()
    return dict(pairs)


def _unique(items):
    if len(dict(items))!=len(items):
        raise ValueError()
    return dict(items)


def _lookup(data, values):
    if len(data)>12:
        return False
    for key,value in data.items():
        if _NUMBER.fullmatch(key) and re.fullmatch(r"\d{1,14}",value):
            continue
        if _TERM.fullmatch(key) and (value in values or value==""):
            continue
        if key in {"sort","order","direction"} and value.lower() in {"asc","desc"}:
            continue
        return False
    return True


def _post(req,managed=False):
    content=next((v for k,v in req.get("headers",{}).items() if k.lower()=="content-type"),"")
    mime=content.lower().split(";")[0].strip()
    data=req.get("postData","")
    if not data or len(data)>16384:
        raise ValueError()
    if mime=="application/x-www-form-urlencoded":
        return _pairs(data)
    if mime=="application/json":
        obj=json.loads(data,object_pairs_hook=_unique)
        if type(obj) is not dict or len(obj)>40 or any(type(v) not in (str,bool,int) for v in obj.values()):
            raise ValueError()
        if managed:
            return obj
        return {k:str(v).lower() if type(v) is bool else str(v) for k,v in obj.items()}
    raise ValueError()


def _verify_blob(blob,upload,delimiter):
    """Hash CDP's base64 entries in slices, avoiding a second full allocation."""
    if len(blob)!=4*((upload.size+2)//3):
        raise ValueError()
    digest=hashlib.sha256()
    size=0
    previous=b""
    for index in range(0,len(blob),256*1024):
        block=base64.b64decode(blob[index:index+256*1024],validate=True)
        if delimiter in previous+block:
            raise ValueError()
        previous=block[-len(delimiter):]
        size+=len(block)
        digest.update(block)
    if size!=upload.size or digest.hexdigest()!=upload.digest:
        raise ValueError()


def _multipart(req,upload):
    # Chromium emits alternating envelope and File entries. A file input with "multiple"
    # produces repeated parts under its name. Check the exact ordered set per input, even
    # when the order users picked the controls differs from their order in the form.
    from .crew_transfer import MAX_FILES, MAX_TOTAL
    content=next((v for k,v in req.get("headers",{}).items() if k.lower()=="content-type"),"")
    if not re.fullmatch(r"multipart/form-data;\s*boundary=[a-zA-Z0-9_-]{8,128}",content,re.I):
        raise ValueError()
    batch=isinstance(upload,dict)
    expected=upload if batch else {None:(upload,)}
    count=sum(len(files) for files in expected.values())
    chunks=req.get("postDataEntries",[])
    if (not 1<=count<=MAX_FILES or any(not items for items in expected.values())
            or sum(f.size for items in expected.values() for f in items)>MAX_TOTAL
            or len(chunks)!=2*count+1 or not all(x.get("bytes") for x in chunks)
            or sum(len(x["bytes"]) for x in chunks[::2])>60000):
        raise ValueError()

    # Only parse the small envelope. Bind each omitted blob to its unique position
    # in that envelope. Reject folded, duplicate or unrecognized headers.
    delimiter=b"--"+content.split("=",1)[1].encode("ascii")
    markers=[secrets.token_hex(32).encode("ascii") for _ in range(count)]
    body=base64.b64decode(chunks[0]["bytes"],validate=True)
    for i,marker in enumerate(markers):
        body+=marker+base64.b64decode(chunks[2*i+2]["bytes"],validate=True)
    parts=body.split(delimiter)
    if parts[0] or parts[-1]!=b"--\r\n" or len(parts)>42+MAX_FILES:
        raise ValueError()

    result={}
    seen=0
    for part in parts[1:-1]:
        if not part.startswith(b"\r\n") or not part.endswith(b"\r\n"):
            raise ValueError()
        header,sep,data=part[2:-2].partition(b"\r\n\r\n")
        match=re.fullmatch(rb'Content-Disposition: form-data; name="([a-zA-Z_][a-zA-Z0-9_-]{0,63}(?:\[\])?)"'
                           rb'(?:; filename="([^"\r\n]+)"\r\nContent-Type: ([\w./+-]+))?',header)
        if not sep or not match:
            raise ValueError()
        name=match[1].decode()
        if match[2] is None:
            if name in result or name in expected:
                raise ValueError()
            result[name]=data.decode()
            continue
        key=name if batch else None
        prior=result.get(name,())
        if (key not in expected or type(prior) is not tuple or len(prior)>=len(expected[key]) or
                seen>=count or data!=markers[seen]):
            raise ValueError()
        item=expected[key][len(prior)]
        if (match[2].decode()!=item.name or TYPES.get(item.name.rsplit(".",1)[-1].lower())!=match[3].decode()):
            raise ValueError()
        _verify_blob(chunks[2*seen+1]["bytes"],item,delimiter)
        result[name]=prior+(item.name,) if batch else item.name
        seen+=1
    if seen!=count:
        raise ValueError()
    return result


def matches(data,fields):
    # Credentials never enter the plan or the receipt. Opaque hidden tokens may only
    # round-trip unchanged from a website-provided field, verified by its local digest.
    if not data or set(data)-fields.keys():
        return False
    for name,(permitted,required) in fields.items():
        if name not in data:
            if required:
                return False
            continue
        if type(permitted) is tuple:
            if type(data[name]) is not tuple or data[name]!=permitted:
                return False
            continue
        if type(permitted) is bool:
            if data[name] is not permitted:
                return False
            continue
        if type(data[name]) not in (str,int):
            return False
        value=str(data[name]).replace("\r\n","\n")
        if _CSRF.fullmatch(name) or isinstance(permitted,str):
            if hashlib.sha256(value.encode()).hexdigest()!=permitted:
                return False
        elif value not in permitted:
            return False
    return True


class Gate:
    def __init__(self,page,entry,valid):
        self.page=page
        self.entry=entry
        self.valid=valid
        self.opened=False
        self.bad=False
        self.action=""
        self.values=set()
        self.fields={}
        self.destination=""
        self.managed=False
        self.upload=None
        self.posted=False
        self.blocked=False
        self.nav=False
        self.attachment=False
        self.download_document=False
        self.download_request=None
        host="https://"+urlsplit(entry).netloc
        # Strengthen, never replace, the origin's policy. No workers, embedded sites,
        # popups, socket transports or external resources, even during initial load.
        self.csp=("default-src 'none'; sandbox allow-scripts allow-forms allow-same-origin allow-downloads; "
                  "object-src 'none'; frame-src 'none'; worker-src 'none'; base-uri 'none'; "
                  f"form-action {host}; script-src {host} 'unsafe-inline'; style-src {host} 'unsafe-inline'; "
                  f"connect-src {host} blob:; img-src {host} data: blob:; font-src {host} data:")

    async def attach(self):
        # Allow normal on-page JavaScript, not a second transport or a control channel
        # to another tab sharing the user's login. The document CSP also blocks workers.
        await self.page.add_init_script("""for (const name of ['RTCPeerConnection','webkitRTCPeerConnection',
            'BroadcastChannel','WebTransport','SharedWorker','Worker','Notification']) {
            Object.defineProperty(window,name,{value:undefined,configurable:false,writable:false});
        }""")
        await self.page.route_web_socket("**/*",lambda ws:ws.close())
        self.page.on("popup",lambda popup:popup.close())
        self.cdp=await self.page.context.new_cdp_session(self.page)
        await self.cdp.send("Network.setBypassServiceWorker",{"bypass":True})
        await self.cdp.send("Network.setCacheDisabled",{"cacheDisabled":True})
        self.cdp.on("Fetch.requestPaused",self.handle)
        await self.cdp.send("Fetch.enable",{"patterns":[{"urlPattern":"*","requestStage":"Request"}]})

    def begin(self,action,values,fields=None,destination="",upload=None,*,managed=False,download_document=False):
        self.action=action
        self.values=values
        self.fields=fields or {}
        self.destination=destination
        self.managed=managed
        self.download_document=download_document
        self.upload=upload
        self.posted=False
        self.nav=False
        self.attachment=False

    def acceptable(self,event):
        req=event["request"]
        url,method=req["url"],req["method"]
        resource=event.get("resourceType")
        parts=url_parts(url,self.entry)
        path=unquote(parts.path)
        if (not self.valid() or event.get("redirectedRequestId")
                or any(k.lower() in {"x-http-method","x-http-method-override","x-method-override"}
                       for k in req.get("headers",{})) or resource not in {
                "Document","Script","Stylesheet","Font","Image","XHR","Fetch","Other"}):
            return False
        if method=="GET":
            if not self.opened:
                self.opened=url==self.entry.partition("#")[0] and resource=="Document"
                return self.opened
            query=_pairs(parts.query)
            if resource in {"Script","Stylesheet","Font","Image","Other"}:
                return bool(_RESOURCE.search(path) and not _WRITE.search(path) and
                            all(k in {"v","version","hash","t"} and re.fullmatch("[a-zA-Z0-9._-]{1,64}",v)
                                for k,v in query.items()))
            if not _lookup(query,self.values):
                return False
            if (self.action=="download" and not self.attachment and
                    (url==self.destination if self.destination else
                     re.search(r"(?i)/(?:download|export)(?:/[\w.-]+)?$|\.(?:pdf|xlsx|csv|docx|pptx)$",path))):
                if resource=="Document":
                    if not self.download_document:
                        return False
                    self.download_request=event["requestId"]
                self.attachment=True
                return True
            if _WRITE.search(path):
                return False
            if resource=="Document":
                if (self.action not in {"click","next","search"} or self.nav or
                        (self.destination and url!=self.destination)):
                    return False
                if re.search(r"(?i)\.(?:zip|exe|js|pdf|xlsx?|docx?|pptx?|csv|dmg|msi|bat|vbs)$",path):
                    return False
                self.nav=True
                return True
            return bool(_LOOKUP.search(path) or _READ.fullmatch(path))
        if method!="POST" or self.posted or resource not in {"Document","Fetch","XHR"} or parts.query:
            return False
        if (self.action in {"search","next","select","click"} and _LOOKUP.search(path)
                and not _WRITE.search(path)):
            return _lookup(_post(req),self.values)
        if self.action!="submit" or self.destination!=url or not self.fields:
            return False
        if self.managed:
            mime=next((v for k,v in req.get("headers",{}).items() if k.lower()=="content-type"),"")
            if (resource not in {"Fetch","XHR"} or self.upload or
                    mime.split(";")[0].strip().lower()!="application/json"):
                return False
        data=_multipart(req,self.upload) if self.upload else _post(req,self.managed)
        if not matches(data,self.fields):
            return False
        self.posted=True
        return True

    async def handle(self,event):
        key=event["requestId"]
        document=event.get("resourceType")=="Document"
        method=event["request"]["method"]
        try:
            if "responseStatusCode" in event or "responseErrorReason" in event:
                status=event.get("responseStatusCode",0)
                if not self.valid() or not 200<=status<300:
                    raise ValueError()
                headers=event.get("responseHeaders",[])
                declared={h["name"].lower():h["value"].lower() for h in headers}
                mime=declared.get("content-type","").split(";")[0].strip()
                policy=self.csp
                if key==self.download_request:
                    # A second interceptor consumes the attachment and replaces it with 204.
                    # Whichever handler runs first, even a late response cannot become HTML.
                    self.download_request=None
                    if status!=204 and mime not in (*TYPES.values(),"application/octet-stream"):
                        raise ValueError()
                    policy="sandbox; default-src 'none'; form-action 'none'; base-uri 'none'"
                    headers.append({"name":"X-Content-Type-Options","value":"nosniff"})
                elif ("attachment" in declared.get("content-disposition","") or
                      method=="GET" and mime!="text/html"):
                    raise ValueError()
                headers=[x for x in headers if x["name"].lower() not in {"refresh","link"}]
                headers.append({"name":"Content-Security-Policy","value":policy})
                headers.append({"name":"Permissions-Policy","value":"camera=(), microphone=(), geolocation=(), "
                               "display-capture=(), clipboard-read=(), clipboard-write=(), payment=(), usb=()"})
                headers.append({"name":"X-DNS-Prefetch-Control","value":"off"})
                await self.cdp.send("Fetch.continueResponse",{"requestId":key,"responseCode":status,
                                                              "responseHeaders":headers})
                return
            if not self.acceptable(event):
                raise ValueError()
            args={"requestId":key}
            if document:
                args["interceptResponse"]=True
            await self.cdp.send("Fetch.continueRequest",args)
            return
        except Exception:
            if document:
                self.bad=True
            if method!="GET":
                self.blocked=True
            with suppress(Exception):
                await self.cdp.send("Fetch.failRequest",{"requestId":key,"errorReason":"BlockedByClient"})

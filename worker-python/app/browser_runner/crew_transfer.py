"""Bounded file transfers in the employee's running browser. No remote file picker or file paths."""
import asyncio
import base64
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile
import time
from urllib.parse import unquote, urlsplit

from .crew_files import CHUNK, MAX_BYTES, TYPES, check_text, file_hash, inspect_report, save_stream
from .engine import origin


def _site(url):
    parts=urlsplit(url)
    if (parts.scheme!="https" or not parts.hostname or parts.username is not None or parts.password is not None
            or len(parts.fragment)>256 or not re.fullmatch(r"[\w./~-]*",unquote(parts.fragment))
            or "\\" in url or not url.isascii() or len(url)>1600 or any(ord(c)<33 for c in url)):
        raise ValueError()
    return origin(url)


async def _verify(page,url,check):
    if page.is_closed() or page.url!=url or not await check() or page.url!=url:
        raise ValueError()


class _World:
    """Use an isolated JS realm even on pages that modify fetch, File or other globals."""
    def __init__(self,session,context):
        self.session=session
        self.context=context
        self.handle=None

    async def start(self,source,argument):
        answer=await self.session.send("Runtime.evaluate",{
            "expression":"("+source+")("+json.dumps(argument,ensure_ascii=True)+")",
            "contextId":self.context,"awaitPromise":True})
        self.handle=answer["result"].get("objectId")
        if "exceptionDetails" in answer or not self.handle:
            raise ValueError()

    async def call(self,function,arg=None):
        reply=await self.session.send("Runtime.callFunctionOn",{
            "objectId":self.handle,"functionDeclaration":function,"awaitPromise":True,
            "arguments":[{"value":arg}],"returnByValue":True})
        if "exceptionDetails" in reply:
            raise ValueError()
        return reply["result"].get("value")


@asynccontextmanager
async def _world(page):
    session=await page.context.new_cdp_session(page)
    world=None
    try:
        frame=(await session.send("Page.getFrameTree"))["frameTree"]["frame"]["id"]
        context=await session.send("Page.createIsolatedWorld",{"frameId":frame})
        world=_World(session,context["executionContextId"])
        yield world
    finally:
        with suppress(Exception):
            if world and world.handle:
                await session.send("Runtime.releaseObject",{"objectId":world.handle})
        with suppress(Exception):
            await session.detach()


# Keep only a bounded chunk in Python and on the CDP pipe. Chromium owns the authenticated request.
_GET = r"""async ({url,page,max}) => {
    if (location.href!==page) return null;
    const response=await fetch(url,{method:'GET',mode:'same-origin',redirect:'error',cache:'no-store'});
    if (response.status!==200 || response.url!==url || response.redirected || !response.body ||
        Number(response.headers.get('content-length'))>max) {
        if (response.body) await response.body.cancel();
        return null;
    }
    return {reader:response.body.getReader(), mime:response.headers.get('content-type')||'', rest:null};
}"""
_NEXT = r"""async function(limit){
    let bytes=this.rest;
    if (!bytes) {
        const {value,done}=await this.reader.read();
        if (done) return null;
        bytes=value;
    }
    this.rest=bytes.length>limit ? bytes.subarray(limit) : null;
    bytes=bytes.subarray(0,limit);
    if (bytes.toBase64) return bytes.toBase64();
    let s='';
    for(let n=0;n<bytes.length;n+=8192) s+=String.fromCharCode(...bytes.subarray(n,n+8192));
    return btoa(s);
}"""


def _extension(mime, suggested=""):
    mime=mime.split(";",1)[0].lower().strip()
    suffix=Path(suggested).suffix.lstrip(".").lower()
    if suffix and suffix not in TYPES:
        raise ValueError()
    if mime in {"application/octet-stream",""} and suffix:
        return suffix
    guessed=next((ext for ext,t in TYPES.items() if t==mime),None)
    if not guessed or (suffix and suffix!=guessed):
        raise ValueError()
    return guessed


def _write(stream,data):
    if not data or len(data)>CHUNK or stream.tell()+len(data)>MAX_BYTES:
        raise ValueError()
    stream.write(data)


async def _save(stream,extension,page,url,check):
    await _verify(page,url,check)
    text=await asyncio.to_thread(inspect_report,extension,stream)
    await _verify(page,url,check)
    return await asyncio.to_thread(save_stream,extension,stream,text)


async def _fetch(page,link,label,approved,check):
    await _verify(page,approved,check)
    if _site(link.removeprefix("blob:"))!=_site(approved):
        raise ValueError()
    async with _world(page) as world, asyncio.timeout(90):
        await world.start(_GET,dict(url=link,page=approved,max=MAX_BYTES))
        with tempfile.TemporaryFile() as stream:
            try:
                extension=_extension(await world.call("function(){return this.mime}"),label)
                while (chunk:=await world.call(_NEXT,CHUNK)) is not None:
                    if page.url!=approved:
                        raise ValueError()
                    _write(stream,base64.b64decode(chunk,validate=True))
            finally:
                with suppress(Exception):
                    await world.call("async function(){await this.reader.cancel()}")
            return await _save(stream,extension,page,approved,check)


async def download_link(page,url,extension,permit,check):
    """An already selected static link, with one exact GET permitted in a restricted tab."""
    approved=page.url
    if extension not in TYPES or _site(url)!=_site(approved) or not urlsplit(url).path.lower().endswith("."+extension):
        raise ValueError()
    if permit is not None:
        permit.append((url,"GET",None))
    return await _fetch(page,url,"file."+extension,approved,check)


async def _response(session,event,page,approved,check):
    req=event["request"]
    if (req["method"]!="GET" or _site(req["url"])!=_site(approved) or event.get("redirectedRequestId")
            or event.get("responseStatusCode")!=200 or event.get("resourceType") not in {"Document","XHR","Fetch"}):
        raise ValueError()
    headers={h["name"].lower():h["value"] for h in event.get("responseHeaders",[])}
    if int(headers.get("content-length","0"))>MAX_BYTES:
        raise ValueError()
    # Trust neither a remote path nor a Content-Disposition name. Use only its final type hint.
    match=re.search(r"(?i)filename\*?\s*=\s*[^;]*\.([a-z0-9]{2,5})\"?(?:;|$)",headers.get("content-disposition",""))
    hint="file."+match.group(1) if match else urlsplit(req["url"]).path.rsplit("/",1)[-1]
    extension=_extension(headers.get("content-type",""),hint)
    handle=(await session.send("Fetch.takeResponseBodyAsStream",{"requestId":event["requestId"]}))["stream"]
    with tempfile.TemporaryFile() as stream:
        try:
            while True:
                chunk=await session.send("IO.read",{"handle":handle,"size":CHUNK})
                if chunk["data"]:
                    _write(stream,base64.b64decode(chunk["data"],validate=True)
                           if chunk.get("base64Encoded") else chunk["data"].encode("utf-8"))
                if chunk["eof"]:
                    break
        finally:
            with suppress(Exception):
                await session.send("IO.close",{"handle":handle})
        # The response is consumed locally. Do not let the page launch or save another copy.
        await session.send("Fetch.fulfillRequest",{"requestId":event["requestId"],"responseCode":204,"body":""})
        return await _save(stream,extension,page,approved,check)


async def download_button(page,locator,approved_url,check):
    """Capture one authorized click on this tab. Never alter browser-wide download policy."""
    await _verify(page,approved_url,check)
    session=await page.context.new_cdp_session(page)
    queue=asyncio.Queue()
    captured=set()

    def download(item):
        if item.url.startswith("blob:"):
            queue.put_nowait(("blob",item))

    def paused(event):
        captured.add(event["requestId"])
        queue.put_nowait(("response",event))

    page.on("download",download)
    session.on("Fetch.requestPaused",paused)
    try:
        await session.send("Fetch.enable",{"patterns":[{"urlPattern":"https://*","requestStage":"Response",
                                                        "resourceType":kind} for kind in ("Document","XHR","Fetch")]})
        await _verify(page,approved_url,check)
        async with asyncio.timeout(90):
            await locator.click(timeout=5000,no_wait_after=True)
            kind,event=await asyncio.wait_for(queue.get(),12)
            if kind=="blob":
                return await _fetch(page,event.url,event.suggested_filename,approved_url,check)
            result=await _response(session,event,page,approved_url,check)
            captured.discard(event["requestId"])
            return result
    finally:
        page.remove_listener("download",download)
        # Never release an unverified response to the tab by disabling Fetch while it is paused.
        while captured:
            with suppress(Exception):
                await session.send("Fetch.failRequest",{"requestId":captured.pop(),"errorReason":"BlockedByClient"})
        session.remove_listener("Fetch.requestPaused",paused)
        with suppress(Exception):
            await session.send("Fetch.disable")
        with suppress(Exception):
            await session.detach()


def _windows_picker(title):
    """Windows embeddable Python does not include Tcl/Tk. Use the OS common file dialog."""
    import ctypes as c
    from ctypes import wintypes as w

    class OpenFile(c.Structure):
        _fields_=[("size",w.DWORD),("owner",w.HWND),("instance",w.HINSTANCE),("filter",w.LPCWSTR),
                  ("custom",w.LPWSTR),("customLength",w.DWORD),("index",w.DWORD),
                  ("file",w.LPWSTR),("length",w.DWORD),("fileTitle",w.LPWSTR),("titleLength",w.DWORD),
                  ("directory",w.LPCWSTR),("title",w.LPCWSTR),("flags",w.DWORD),
                  ("offset",w.WORD),("extension",w.WORD),("default",w.LPCWSTR),
                  ("data",c.c_void_p),("hook",c.c_void_p),("template",w.LPCWSTR),
                  ("reserved",c.c_void_p),("reserved1",w.DWORD),("flagsEx",w.DWORD)]

    name=c.create_unicode_buffer(32768)
    choice=OpenFile()
    choice.size=c.sizeof(choice)
    choice.filter="Office documents\0"+";".join("*."+ext for ext in TYPES)+"\0\0"
    choice.index=1
    choice.file=c.cast(name,w.LPWSTR)
    choice.length=len(name)
    choice.title=title
    # No shortcuts, recent-file history, directory changes, multiple selection or nonexistent files.
    choice.flags=0x02000000|0x00100000|0x00080000|0x00001000|0x00000800|0x00000008
    return name.value if c.windll.comdlg32.GetOpenFileNameW(c.byref(choice)) else ""


def _native_picker():
    title="Databuddy · 选择本次上传的文件"
    if sys.platform=="win32":
        return _windows_picker(title)
    import tkinter as tk
    from tkinter import filedialog
    root=tk.Tk()
    try:
        root.withdraw()
        root.attributes("-topmost",True)
        return filedialog.askopenfilename(parent=root,title=title,
                filetypes=[("办公文件",tuple("*."+ext for ext in TYPES))])
    finally:
        root.destroy()


@dataclass(frozen=True,repr=False,eq=False)
class Upload:
    name: str
    size: int
    digest: str
    _url: str
    _file: object
    _source: Path
    _identity: tuple
    _expires: float = 0

    def close(self):
        object.__setattr__(self,"_expires",0)
        self._file.close()


def _identity(info):
    return info.st_dev,info.st_ino,info.st_size,info.st_mtime_ns,info.st_ctime_ns


def _inspect_path(path):
    if (not path.is_absolute() or not re.fullmatch(r"[\w() \-.,]{1,115}\.[a-zA-Z0-9]{2,5}",path.name)
            or path.name.startswith(("."," ")) or ".." in path.parts or ".." in path.name
            or path.suffix[1:].lower() not in TYPES or
            re.search(r"(?i)(?:\.exe|\.cmd|\.bat|\.js|\.vbs|\.lnk|\.ps1|\.dll|\.msi|\.xlsm|\.docm|\.pptm)\.",path.name)):
        raise ValueError()
    check_text(path.name)
    if sys.platform=="win32":
        import ctypes
        if not re.fullmatch("[a-zA-Z]:",path.drive) or ctypes.windll.kernel32.GetDriveTypeW(path.anchor)!=3:
            raise ValueError()
    for part in (*reversed(path.parents),path):
        if part.name.casefold() in {".ssh",".aws",".gnupg",".azure",".kube",".config","credentials","secrets"}:
            raise ValueError()
        info=part.lstat()
        if stat.S_ISLNK(info.st_mode) or getattr(info,"st_file_attributes",0)&stat.FILE_ATTRIBUTE_REPARSE_POINT:
            raise ValueError()
    if not stat.S_ISREG(info.st_mode) or not 0<info.st_size<=MAX_BYTES or info.st_nlink!=1:
        raise ValueError()
    return _identity(info)


def _snapshot(chosen,url):
    if not chosen:
        raise ValueError()
    path=Path(chosen)
    expected=_inspect_path(path)
    temp=tempfile.TemporaryFile()
    try:
        flags=os.O_RDONLY|getattr(os,"O_BINARY",0)|getattr(os,"O_NOFOLLOW",0)|getattr(os,"O_NONBLOCK",0)
        with os.fdopen(os.open(path,flags),"rb") as source:
            if expected!=_identity(os.fstat(source.fileno())):
                raise ValueError()
            while chunk:=source.read(CHUNK):
                _write(temp,chunk)
            if expected!=_identity(os.fstat(source.fileno())) or expected!=_inspect_path(path):
                raise ValueError()
        size=temp.tell()
        if size!=expected[2]:
            raise ValueError()
        # An upload never releases the file's text to the planner.
        inspect_report(path.suffix[1:].lower(),temp)
        return Upload(path.name,size,file_hash(temp),url,temp,path,expected)
    except BaseException:
        temp.close()
        raise


async def choose_upload(approved_url,confirm):
    """The native picker is the only source of a file name. No download or server path is accepted."""
    _site(approved_url)
    if (os.environ.get("BROWSER_DESKTOP_SESSION")!="1" or os.environ.get("BROWSER_INTERACTIVE_HEADED")!="true"
            or len(approved_url)>300):
        raise ValueError()
    picked=_native_picker() if sys.platform=="darwin" else await asyncio.to_thread(_native_picker)
    try:
        upload=await asyncio.to_thread(_snapshot,picked,approved_url)
    except Exception:
        raise ValueError("未选择可安全上传的办公文件") from None
    try:
        summary=("批准后网站可以立即读取整个文件。请核对本次上传，取消则不交给网站。\n"
                 f"目标页面：{approved_url}\n文件：{upload.name}\n大小：{upload.size:,} 字节\n"
                 f"SHA-256：{upload.digest}")
        if await confirm(summary) is not True or upload._identity!=_inspect_path(upload._source):
            raise ValueError()
        object.__setattr__(upload,"_expires",time.monotonic()+120)
        return upload
    except BaseException:
        upload.close()
        raise


# Stage bounded pieces only inside a fresh isolated world. The page gets a File, never a local path.
# Require a single, live target and the same HTTPS origin for any native form action.
_INPUT = r"""({url})=>{
    const inputs=document.querySelectorAll('input[type="file" i]');
    const field=inputs[0];
    if (location.href!==url || inputs.length!==1 || field.disabled || field.multiple ||
        field.files.length || field.webkitdirectory || (field.form && new URL(field.form.action).origin!==location.origin))
        return null;
    return {url,field,parts:[]};
}"""
_CHUNK = r"""function(raw) {
    const data=Uint8Array.fromBase64 ? Uint8Array.fromBase64(raw) : Uint8Array.from(atob(raw),c=>c.charCodeAt(0));
    this.parts.push(new Blob([data]));
}"""
_INSTALL = r"""function({name,type,size}){
    const {field,url}=this;
    if (location.href!==url || !field.isConnected || field.disabled || field.multiple || field.files.length ||
        field.webkitdirectory || field!==document.querySelector('input[type="file" i]') ||
        (field.form && new URL(field.form.action).origin!==location.origin)) return false;
    const file=new File(this.parts,name,{type});
    if (file.size!==size) return false;
    const files=new DataTransfer();
    files.items.add(file);
    field.files=files.files;
    field.dispatchEvent(new Event('input',{bubbles:true}));
    field.dispatchEvent(new Event('change',{bubbles:true}));
    return true;
}"""


async def upload_file(page,locator,approved_url,upload,check):
    """Release the selected snapshot once, only to the exact approved page and input."""
    deadline=upload._expires
    object.__setattr__(upload,"_expires",0)
    if approved_url!=upload._url or time.monotonic()>=deadline:
        raise ValueError()
    await _verify(page,approved_url,check)
    files=page.locator('input[type="file" i]')
    if await files.count()!=1 or await locator.and_(files).count()!=1:
        raise ValueError()
    async with _world(page) as world, asyncio.timeout(90):
        await world.start(_INPUT,dict(url=approved_url))
        digest=hashlib.sha256()
        upload._file.seek(0)
        while data:=upload._file.read(CHUNK):
            if page.url!=approved_url:
                raise ValueError()
            digest.update(data)
            await world.call(_CHUNK,base64.b64encode(data).decode("ascii"))
        await _verify(page,approved_url,check)
        if (digest.hexdigest()!=upload.digest or upload._identity!=_inspect_path(upload._source)
                or time.monotonic()>=deadline or await locator.and_(files).count()!=1):
            raise ValueError()
        if await world.call(_INSTALL,dict(name=upload.name,type=TYPES[Path(upload.name).suffix[1:].lower()],
                                          size=upload.size)) is not True:
            raise ValueError()
    return "本人已在本机确认，文件已交给指定网页。请核对网站接收结果。"

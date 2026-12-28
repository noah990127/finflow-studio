"""Single browser-pool router. A disconnected owner never falls back to a server slot."""
import asyncio
from contextlib import closing, suppress
import hashlib
import httpx
import json
import re
import secrets
import time

from starlette.responses import JSONResponse
from starlette.websockets import WebSocketDisconnect

CREW_READ = "/runner/crew/read"
CREW_PREPARE = "/runner/crew/prepare"
CREW_COMPLETE = "/runner/crew/complete"
CREW = {CREW_READ,CREW_PREPARE,CREW_COMPLETE}
RUNNER = {"/runner/"+s for s in ("sites", "run", "inspect", "explore", "session/open", "session/observe",
    "session/act", "session/commit", "session/preview", "session/close", "session/login",
    "session/restart_login", "session/resume", "session/status")} | CREW
AGENT = {"/", "/procedures/export", "/procedures/validate", "/procedures/repair",
         "/procedures/progress", "/procedures/source-assessment"}
CAPABILITIES = ["desktop-v1","archived-replay-v1","project-attachments-v1","attachment-evidence-v2",
                "read-only-verification-v1","component-delivery-v1"]
LIMIT = 32 * 1024 * 1024


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def allowed(path, body):
    return isinstance(body, dict) and (path in RUNNER or (path in AGENT and
        (path != "/" or body.get("method") in ("message/send", "tasks/get", "tasks/cancel"))))


class Peer:
    def __init__(self, ws):
        self.ws = ws
        self.pending = {}
        self.write = asyncio.Lock()

    async def call(self, path, body):
        if len(self.pending) >= 12:
            return JSONResponse({"error":"电脑正忙，请稍后核对"}, 429)
        nonce = secrets.token_hex(16)
        packet = json.dumps(dict(id=nonce, path=path, body=body),ensure_ascii=False)
        if len(packet.encode()) > LIMIT:
            return JSONResponse({"error":"请求超过本机浏览器容量"},413)
        future = self.pending[nonce] = asyncio.get_running_loop().create_future()
        try:
            async with asyncio.timeout(138 if path in RUNNER else 17):
                async with self.write:
                    await self.ws.send_text(packet)
                response = await future
                status = response.get("status")
                if type(status) is not int or not 200 <= status < 600:
                    raise ValueError
                return JSONResponse(response["body"], status)
        finally:
            self.pending.pop(nonce, None)

    def stop(self):
        for future in list(self.pending.values()):
            if not future.done():
                future.set_exception(ConnectionError())


class DesktopRouter:
    """Pair from an authenticated web session and confirm owner at the keyboard.
    Only a digest of the per-device grant survives a restart. No task spool or retries.
    """
    def __init__(self, routes, grant_url="", token=""):
        self.grant_url = grant_url
        self.token = token
        self.routes = routes
        self.online = {}
        self.codes = {}
        with closing(routes.connect()) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS browser_desktop (owner TEXT PRIMARY KEY, "
                       "credential TEXT NOT NULL UNIQUE, expires INTEGER NOT NULL)")

    def owner(self, credential):
        with closing(self.routes.connect()) as db:
            row = db.execute("SELECT owner FROM browser_desktop WHERE credential=? AND expires>?",
                             (credential, time.time())).fetchone()
            return row[0] if row else None

    async def grant(self, **query):
        # No cache. A stale socket is not proof of current authorization.
        async with httpx.AsyncClient(trust_env=False, timeout=3) as client:
            answer = await client.post(self.grant_url, json=query,
                                       headers={"Authorization":"Bearer "+self.token})
            answer.raise_for_status()
            return answer.json()

    async def authorized(self, credential):
        if not self.grant_url:
            return self.owner(credential)
        try:
            return (await self.grant(digest=credential)).get("owner")
        except (httpx.HTTPError, ValueError, AttributeError):
            return None

    async def manage(self, actor, body):
        if actor.casefold()=="default" or not re.fullmatch(r"[a-zA-Z0-9._@-]{1,128}",actor):
            return JSONResponse({"error":"请使用本人账号"},403)
        op = body.get("operation")
        if self.grant_url:
            if op != "status":
                return JSONResponse({"error":"请在桌面助手中管理设备授权"},409)
            try:
                grant = await self.grant(actor=actor)
            except (httpx.HTTPError, ValueError):
                return JSONResponse({"error":"授权服务暂不可用"},503)
            peer = self.online.get(actor)
            return JSONResponse(dict(mode="desktop", unified=True, paired=bool(grant),
                                     online=bool(peer and grant and peer.device == grant["device"]),
                                     device=grant.get("device"), tenant=grant.get("tenant"), expires=grant.get("expires",0)))
        with closing(self.routes.connect()) as db, db:
            if op == "revoke":
                db.execute("DELETE FROM browser_desktop WHERE owner=?", (actor,))
                for key, entry in list(self.codes.items()):
                    if entry[1] == actor:
                        self.codes.pop(key, None)
            row = db.execute("SELECT expires FROM browser_desktop WHERE owner=? AND expires>?",
                             (actor,time.time())).fetchone()
        if op=="revoke":
            peer = self.online.pop(actor,None)
            if peer:
                peer.stop()
                with suppress(Exception):
                    await asyncio.wait_for(peer.ws.close(4403),2)
        if op=="pair":
            code = body.get("code")
            if not isinstance(code,str) or not re.fullmatch("[A-Za-z0-9_-]{16}",code):
                return JSONResponse({"error":"配对码无效"},400)
            entry=self.codes.get(digest(code))
            if row or not entry or entry[1] or entry[0] < time.monotonic():
                return JSONResponse({"error":"配对码无效、已用或已绑定"},409)
            entry[1]=actor
            entry[2].set_result(actor)
        elif op not in ("status","revoke"):
            return JSONResponse({"error":"无效操作"},400)
        return JSONResponse(dict(mode="desktop",paired=bool(row),online=bool(row and actor in self.online),
                                 expires=row[0] if row else 0))

    async def forward(self, actor, path, body):
        if path=="/desktop/manage":
            return await self.manage(actor,body)
        if path=="/viewer/status":
            return JSONResponse({"available":False,"desktop":True})
        if not allowed(path,body):
            return JSONResponse({"error":"禁止此操作"},403)
        peer=self.online.get(actor)
        if not peer or await self.authorized(peer.credential)!=actor or self.online.get(actor) is not peer:
            return JSONResponse({"error":"本机浏览器未配对或离线，请在网站授权中检查连接"},503)
        if path in RUNNER and "owner" in body and body["owner"]!=actor:
            return JSONResponse({"error":"身份不一致"},403)
        try:
            if path in CREW:
                # Never send to a legacy browser credential or an account's different organization.
                if not self.grant_url or body.get("owner") != actor or not peer.device or not peer.tenant or (
                        body.get("device"), body.get("tenant")) != (peer.device, peer.tenant):
                    return JSONResponse({"error":"请核对本组织的设备授权"},403)
                reply = await peer.call(path,body)
                current = await self.grant(digest=peer.credential)
                if self.online.get(actor) is not peer or (
                        current.get("owner"), current.get("device"), current.get("tenant")) != (
                        actor, peer.device, peer.tenant):
                    return JSONResponse({"error":"设备授权已改变"},403)
                return reply
            return await peer.call(path,body)
        except (TimeoutError, ConnectionError, WebSocketDisconnect, httpx.HTTPError, ValueError, KeyError, RuntimeError):
            return JSONResponse({"error":"本机连接中断，执行结果待核对，请勿重复提交"},502)

    async def socket(self, ws):
        if ws.headers.get("origin") or ws.url.query or len(self.codes)>=128:
            return await ws.close(4403)
        await ws.accept()
        peer=Peer(ws)
        owner=key=None
        try:
            intro=await asyncio.wait_for(ws.receive_json(),8)
            if not isinstance(intro,dict) or intro.get("version")!=1 or not isinstance(intro.get("secret"),str) or not re.fullmatch(
                    r"[A-Za-z0-9_-]{43}",intro["secret"]):
                return
            peer.credential=digest(intro["secret"])
            if self.grant_url:
                if intro.get("pair") is not False or intro.get("unified") is not True:
                    return
                try:
                    grant=await self.grant(digest=peer.credential)
                except (httpx.HTTPError, ValueError):
                    return
                owner=grant.get("owner")
                peer.device=grant.get("device")
                peer.tenant=grant.get("tenant")
            elif intro.get("unified"):
                return
            else:
                owner=self.owner(peer.credential)
            if intro.get("pair") is True and not owner:
                code=secrets.token_urlsafe(12)
                key=digest(code)
                ready=asyncio.get_running_loop().create_future()
                entry=self.codes[key]=[time.monotonic()+180,None,ready]
                await ws.send_json(dict(code=code))
                owner=await asyncio.wait_for(ready,180)
                await ws.send_json(dict(confirm=owner))
                answer=await asyncio.wait_for(ws.receive_json(),60)
                if self.codes.get(key) is not entry or answer!={"approve":owner}:
                    return
                with closing(self.routes.connect()) as db, db:
                    if not db.execute("INSERT OR IGNORE INTO browser_desktop VALUES(?,?,?)",
                                      (owner,peer.credential,int(time.time())+30*86400)).rowcount:
                        return
                self.codes.pop(key,None)
            if not owner or owner in self.online:
                return await ws.send_json(dict(refused=True))
            self.online[owner]=peer
            await ws.send_json(dict(owner=owner,device=peer.device,tenant=peer.tenant)
                               if self.grant_url else dict(owner=owner))
            while True:
                msg=await asyncio.wait_for(ws.receive_json(),45)
                if await self.authorized(peer.credential)!=owner:
                    break
                if msg=={"heartbeat":True}:
                    continue
                future=peer.pending.get(msg["id"])
                if future and not future.done():
                    future.set_result(msg)
        except (TimeoutError, WebSocketDisconnect, ValueError, KeyError, TypeError, RuntimeError):
            pass
        finally:
            if key:
                self.codes.pop(key,None)
            if self.online.get(owner) is peer:
                self.online.pop(owner,None)
            peer.stop()
            with suppress(Exception):
                await ws.close()

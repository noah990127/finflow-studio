"""Outbound-only desktop client. Run from the installed, employee-owned runtime."""
import argparse
import asyncio
import json
import os
from pathlib import Path
import secrets
import ssl
import sys
from urllib.parse import urlsplit

import httpx
from websockets.asyncio.client import connect
from websockets.exceptions import WebSocketException
from .browser_pool.desktop import LIMIT, RUNNER, CREW, CREW_READ, CREW_PREPARE, CREW_COMPLETE, allowed


def endpoint(origin):
    parts = urlsplit(origin)
    if (parts.scheme != "https" or not parts.hostname or parts.username or parts.password
            or parts.path not in ("", "/") or parts.query or parts.fragment):
        raise ValueError("请使用工作台 HTTPS 根地址")
    return "wss://" + parts.netloc + "/browser-desktop/socket"


def workstation():
    if any(k in os.environ for k in ("DATABUDDY_SERVER","KUBERNETES_SERVICE_HOST","SSH_CONNECTION","container")):
        return False
    if sys.platform == "win32":
        import ctypes
        session = ctypes.c_ulong()
        return bool(ctypes.windll.kernel32.ProcessIdToSessionId(os.getpid(),ctypes.byref(session)) and session.value)
    if os.geteuid()==0 or Path("/.dockerenv").exists() or Path("/run/.containerenv").exists():
        return False
    if sys.platform == "darwin":
        return Path("/dev/console").stat().st_uid == os.geteuid()
    return bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))


def configure(root):
    # Neither server credentials nor externally reachable HTTP/CDP listeners.
    os.environ.update(BROWSER_DESKTOP_SESSION="1", BROWSER_REMOTE_VIEW_ENABLED="false",
                      BROWSER_AGENT_DATA_DIR=str(root), BROWSER_AGENT_TOKEN=secrets.token_urlsafe(32),
                      BROWSER_RUNNER_TOKEN=secrets.token_urlsafe(32), BROWSER_INTERACTIVE_HEADED="true",
                      ANONYMIZED_TELEMETRY="false", BROWSER_USE_CLOUD_SYNC="false",
                      PYTHON_DOTENV_DISABLED="1")
    os.environ.pop("BROWSER_USE_SANDBOXED",None)
    if os.environ.get("BROWSER_MODEL_API_KEY_FILE"):
        key=Path(os.environ["BROWSER_MODEL_API_KEY_FILE"])
        if (not key.is_absolute() or key.is_symlink() or not key.is_file() or key.stat().st_size>8192
                or (os.name!="nt" and key.stat().st_mode & 0o077) or os.environ.get("BROWSER_MODEL_API_KEY")):
            raise ValueError("请仅配置本人可读的模型授权文件，不能同时设置两种授权")
        os.environ["BROWSER_MODEL_API_KEY"]=key.read_text(encoding="utf-8").strip()


# One managed session per process. The idle decision and request admission run
# on the same event loop, including when the websocket is reconnecting.
_inflight = set()
_crew = None


def idle_for_update():
    if _inflight or _crew and _crew.jobs:
        return False
    agent = sys.modules.get("app.browser_agent.service")
    runner = sys.modules.get("app.browser_runner.app")
    finalization = sys.modules.get("app.browser_agent.finalization_jobs")
    if runner and runner.browsers.sessions:
        return False
    if agent and any(e.task.status.state not in agent.TERMINAL or (e.job and not e.job.done())
                     for e in agent.executor.executions.values()):
        return False
    return not finalization or all(job.done() for job in finalization.jobs.values())


async def session(ws, owner, desktop=None):
    from .browser_agent import service as agent
    from .browser_runner import app as runner
    global _crew
    from .browser_runner.crew_actions import CrewActions
    _crew = CrewActions(desktop,runner.browsers)
    write = asyncio.Lock()
    active = _inflight

    async def reply(msg):
        path, body = msg["path"], msg["body"]
        use_runner = path in RUNNER
        try:
            if not allowed(path,body) or (use_runner and body.get("owner",owner)!=owner):
                raise ValueError
            if path in CREW:
                # Deliberately not an HTTP route on the browser runner service.
                from .browser_runner.crew_read import read_page
                if not desktop or not workstation():
                    raise ValueError
                # Each dynamic interaction is prepared (including local review) and committed separately.
                # The browser-pool call must outlive the GUI timeout, even when selecting a large file.
                dynamic = body.get("tool") in ("BROWSER_INTERACT", "BROWSER_GOAL")
                timeout = {CREW_PREPARE: 100 if dynamic else 60, CREW_READ: 35, CREW_COMPLETE: 105}[path]
                async with asyncio.timeout(timeout):
                    if path==CREW_READ:
                        result = await read_page(body, desktop, runner.browsers)
                    elif path==CREW_PREPARE:
                        result = await _crew.prepare(body)
                    else:
                        result = await _crew.complete(body)
                data = dict(id=msg["id"],status=200,body=result)
            else:
                key = os.environ["BROWSER_RUNNER_TOKEN" if use_runner else "BROWSER_AGENT_TOKEN"]
                transport = httpx.ASGITransport(app=runner.app if use_runner else agent.app)
                headers={"Authorization":"Bearer "+key,"X-Finflow-Owner":owner}
                async with httpx.AsyncClient(transport=transport, base_url="http://desktop.invalid",trust_env=False) as client:
                    answer = await client.post(path.removeprefix("/runner"),json=body,headers=headers)
                    data = dict(id=msg["id"],status=answer.status_code,body=answer.json())
            packet=json.dumps(data,allow_nan=False,ensure_ascii=False)
            if len(packet.encode())>LIMIT:
                raise ValueError
        except Exception:
            packet=json.dumps(dict(id=msg["id"],status=502,body={"error":"本机执行失败，请核对窗口和任务状态"}))
        async with write:
            await ws.send(packet)

    async def pulse():
        while True:
            await asyncio.sleep(12)
            async with write:
                await ws.send('{"heartbeat":true}')

    def finished(task):
        active.discard(task)
        if not task.cancelled() and task.exception() is not None:
            asyncio.create_task(ws.close())

    async with agent.lifespan(agent.sdk_app),runner.lifespan(runner.app):
        heartbeat=asyncio.create_task(pulse())
        try:
            async for raw in ws:
                if asyncio.current_task().cancelling():
                    break
                msg=json.loads(raw)
                if not isinstance(msg,dict) or set(msg)!={"id","path","body"} or len(active)>=12:
                    break
                task=asyncio.create_task(reply(msg))
                active.add(task)
                task.add_done_callback(finished)
        finally:
            tasks=[heartbeat,*active]
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks,return_exceptions=True)
            await _crew.close()
            _crew = None


async def run(origin, home, pair, autostart=False, managed=None):
    address=endpoint(origin)
    state=home/"browser.json"
    tls=ssl.create_default_context()
    if managed is not None:
        secret,owner=managed["secret"],managed["owner"]
        if managed.get("ca"):
            tls.load_verify_locations(cadata=managed["ca"])
    elif pair:
        if state.exists():
            raise ValueError("已有配对，请先在网页解除绑定，再在本机执行 forget")
        secret=secrets.token_urlsafe(32)
        owner=None
    else:
        if state.is_symlink() or (os.name!="nt" and state.stat().st_mode & 0o077):
            raise ValueError("本机授权文件权限无效")
        saved=json.loads(state.read_text(encoding="utf-8"))
        if saved["origin"]!=origin:
            raise ValueError("工作台地址已变更，请重新配对")
        secret,owner=saved["secret"],saved["owner"]
    # A new pairing gets new data, even if a different employee uses the computer.
    import hashlib
    configure(home/"profiles"/hashlib.sha256(secret.encode()).hexdigest()[:32])
    delay=1
    while True:
        try:
            async with connect(address,ssl=tls,proxy=None,compression=None,
                               max_size=LIMIT,open_timeout=12,ping_interval=10,ping_timeout=12) as ws:
                await ws.send(json.dumps(dict(version=1,pair=pair,secret=secret,unified=managed is not None)))
                hello=json.loads(await asyncio.wait_for(ws.recv(),12))
                if pair:
                    print("在个人工作台「网站授权 → 本机浏览器」输入此码，3 分钟内有效",hello["code"],flush=True)
                    owner=json.loads(await asyncio.wait_for(ws.recv(),190))["confirm"]
                    print("请核对工作台和本人账号",origin,owner,flush=True)
                    if await asyncio.to_thread(input,"仅本人账号输入 YES 确认绑定：")!="YES":
                        return
                    await ws.send(json.dumps(dict(approve=owner)))
                    hello=json.loads(await asyncio.wait_for(ws.recv(),12))
                if hello.get("owner")!=owner:
                    raise ValueError("本机授权已撤销、已过期或另一实例在线，请核对配对状态")
                if pair:
                    with state.open("x",encoding="utf-8") as f:
                        json.dump(dict(owner=owner,secret=secret,origin=origin),f)
                    if autostart:
                        from .browser_startup import set_startup
                        set_startup(True)
                    pair=False
                print("已连接。浏览器将在这台电脑上打开。",flush=True)
                delay=1
                await session(ws,owner,hello if managed is not None else None)
        except (OSError, WebSocketException,TimeoutError):
            if pair:
                raise ValueError("配对超时或连接失败，请核对授权与企业证书") from None
        await asyncio.sleep(delay)
        delay=min(30,delay*2)


async def supervised(settings, home):
    # The parent holds the pipe for the lifetime of its grant. Also works on Windows
    # where the default event loop cannot add_reader() for an anonymous pipe.
    import threading
    loop = asyncio.get_running_loop()
    task = asyncio.create_task(run(settings["origin"],home,False,managed=settings))

    def drain():
        if idle_for_update():
            task.cancel()

    def watch():
        try:
            while os.read(0,1) == b"U":
                loop.call_soon_threadsafe(drain)
        finally:
            loop.call_soon_threadsafe(task.cancel)

    threading.Thread(target=watch,daemon=True).start()
    await task


def managed_main():
    os.umask(0o077)
    if not workstation() or sys.stdin.isatty():
        sys.exit(1)
    try:
        settings=json.loads(sys.stdin.buffer.readline(2**21))
        home=Path.home()/".databuddy"/"desktop-assistant"
        if os.environ.pop("DATABUDDY_SYSTEM_CHROME", None) == "1":
            from .browser_agent.installed_chrome import resolve_chrome
            os.environ["BROWSER_EXECUTABLE_PATH"] = str(resolve_chrome())
            # Do not let different browser versions upgrade each other's profile.
            home = home/"system-chrome"
        home.mkdir(mode=0o700,parents=True,exist_ok=True)
        asyncio.run(supervised(settings, home))
    except (asyncio.CancelledError, KeyboardInterrupt):
        pass
    except Exception:
        # Never print stdin, environment or browser artifacts on startup failure.
        sys.exit(1)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation",choices=["pair","run","forget","enable","disable"])
    parser.add_argument("--studio")
    parser.add_argument("--autostart",action="store_true")
    args=parser.parse_args()
    os.umask(0o077)
    home=Path.home()/".databuddy"/"browser-desktop"
    home.mkdir(mode=0o700,parents=True,exist_ok=True)
    state=home/"browser.json"
    from .browser_startup import set_startup
    if args.operation in {"enable","disable","forget"}:
        if args.operation=="enable" and not state.exists():
            sys.exit("请先配对")
        set_startup(args.operation=="enable")
        if args.operation!="forget":
            return
    if args.operation=="forget":
        state.unlink(missing_ok=True)
        print("已删除本机授权。请在网页解除绑定，按企业规则单独处理浏览器资料。")
        return
    if not workstation():
        sys.exit("请在本人已登录的办公电脑桌面运行浏览器助手。")
    if not args.studio and not state.is_file():
        sys.exit("首次配对请使用 pair --studio 工作台HTTPS地址")
    try:
        origin=args.studio or json.loads(state.read_text(encoding="utf-8"))["origin"]
        asyncio.run(run(origin,home,args.operation=="pair",args.autostart))
    except KeyboardInterrupt:
        pass
    except (ValueError,KeyError,OSError) as error:
        sys.exit(str(error) if type(error) is ValueError else "请核对企业证书、助手配置及网页配对状态")


if __name__ == "__main__":
    main()

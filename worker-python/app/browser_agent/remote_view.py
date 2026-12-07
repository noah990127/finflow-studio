"""Slot-local view transport. Native VNC ports are never exposed to browsers.

A separate view-only VNC server enforces read-only mode independently from noVNC.
Only the current, explicitly paused task may open the interactive VNC server.
"""
import asyncio
from contextlib import suppress
import os
from starlette.websockets import WebSocket, WebSocketDisconnect


class RemoteView:
    def __init__(self, enabled=None):
        self.enabled = (os.environ.get('BROWSER_REMOTE_VIEW_ENABLED') == 'true') if enabled is None else enabled
        self.connections = {}

    def status(self, execution):
        if not self.enabled or not execution:
            return {'available': False}
        state = execution.task.status.state.value
        if not execution.slot_active or not execution.focus:
            return {'available': False,'state':state}
        if state not in {'working', 'input-required'} or execution.task.metadata.get('procedureState') == 'FINALIZING':
            return {'available': False,'state':state}
        interactive = state == 'input-required' and execution.interaction.get('kind') in {'LOGIN', 'INPUT', 'VERIFICATION', 'PREPARE'}
        teaching_result = execution.task.metadata.get('teachingResult')
        recovery = execution.task.metadata.get('humanRecovery')
        review_mode = 'verification' if execution.task.metadata.get('verificationOnly') or execution.task.metadata.get('manualOutcome') else 'fixed' if execution.replay and not execution.task.metadata.get('replayPreparationEligible') else None
        return {'available': True, 'interactive': interactive, 'promptId': execution.prompt_id,
                **({'teachingResult': teaching_result} if teaching_result else {}),
                **({'humanRecovery': recovery} if recovery else {}),
                **({'takeoverMode': review_mode} if review_mode else {}),
                'state': state, **({'preparationHandoff': True} if interactive and execution.interaction.get('kind')=='PREPARE' else {}), **({'teaching': True} if interactive and getattr(execution,'teaching_active',False) else {}), 'takeoverRequested': execution.takeover_requested, 'canTakeover': state == 'working'}

    async def revoke(self, task_id, *, all_views=False):
        # Close the socket to the interactive VNC server BEFORE the Agent resumes.
        entries = list(self.connections.get(task_id, {}).values())
        for interactive, writer in entries:
            if all_views or interactive:
                writer.close()
        for interactive, writer in entries:
            if all_views or interactive:
                with suppress(Exception):
                    await asyncio.wait_for(writer.wait_closed(), 1)

    async def serve(self, scope, receive, send, execution, mode, prompt_id):
        ws = WebSocket(scope, receive=receive, send=send)
        status = self.status(execution)
        interactive = mode == 'control'
        if not status.get('available') or mode not in {'view','control'} or (interactive and
           (not status['interactive'] or prompt_id != status['promptId'])):
            await ws.close(code=1008); return
        task_id = execution.task.id
        connections = self.connections.setdefault(task_id,{})
        if len(connections) >= 3 or interactive and any(control for control,_ in connections.values()):
            await ws.close(code=1008); return
        port = int(os.environ.get('BROWSER_VNC_CONTROL_PORT','5902') if interactive else os.environ.get('BROWSER_VNC_VIEW_PORT','5901'))
        try:
            reader,writer = await asyncio.wait_for(asyncio.open_connection('127.0.0.1',port),3)
        except (OSError,TimeoutError):
            await ws.close(code=1013); return
        # Recheck after opening the local connection; it may have resumed while awaiting.
        fresh = self.status(execution)
        connections = self.connections.setdefault(task_id,{})
        if not fresh.get('available') or len(connections)>=3 or interactive and (not fresh.get('interactive') or fresh['promptId']!=prompt_id or any(control for control,_ in connections.values())):
            writer.close(); await ws.close(code=1008); return
        key = object(); connections[key]=(interactive,writer)
        async def from_vnc():
            while data := await reader.read(65536):
                await ws.send_bytes(data)
        async def to_vnc():
            while True:
                data = await ws.receive_bytes()
                fresh=self.status(execution)
                if not fresh.get('available') or interactive and (not fresh.get('interactive') or fresh['promptId']!=prompt_id):
                    return
                if len(data)>1024*1024: return
                writer.write(data); await writer.drain()
        jobs=[]
        try:
            await ws.accept(subprotocol='binary' if 'binary' in scope.get('subprotocols',[]) else None)
            jobs=[asyncio.create_task(from_vnc()),asyncio.create_task(to_vnc())]
            await asyncio.wait(jobs,return_when=asyncio.FIRST_COMPLETED)
        except (WebSocketDisconnect, OSError, RuntimeError):
            pass
        finally:
            for job in jobs: job.cancel()
            await asyncio.gather(*jobs,return_exceptions=True)
            writer.close()
            with suppress(Exception): await writer.wait_closed()
            connections.pop(key,None)
            if not connections:self.connections.pop(task_id,None)
            with suppress(Exception): await ws.close()


class DisplayLease:
    """One disposable virtual desktop per active task on a pre-provisioned slot.

    Display teardown also prevents a subsequent user from seeing an old window.
    The slot's owner-scoped browser profile survives separately from the display.
    """
    def __init__(self):
        self.processes=[]
        self.display=os.environ.get('DISPLAY',':99')

    async def spawn(self,*args):
        env={key:os.environ[key] for key in ('PATH','HOME','DISPLAY','LANG','LC_ALL','XDG_RUNTIME_DIR','TMPDIR') if key in os.environ}
        env['DISPLAY']=self.display
        process=await asyncio.create_subprocess_exec(*args,env=env,stdout=asyncio.subprocess.DEVNULL,stderr=asyncio.subprocess.DEVNULL)
        self.processes.append(process)
        return process

    async def wait_until(self,probe):
        for _ in range(50):
            if any(p.returncode is not None for p in self.processes):
                raise RuntimeError('浏览器虚拟显示服务启动失败')
            if await probe():return
            await asyncio.sleep(.1)
        raise RuntimeError('浏览器虚拟显示服务启动超时')

    async def __aenter__(self):
        try:
            await self.spawn('Xvfb',self.display,'-screen','0','1440x900x24','-nolisten','tcp','-noreset')
            async def display_ready():
                proc=await asyncio.create_subprocess_exec('xdpyinfo','-display',self.display,stdout=asyncio.subprocess.DEVNULL,stderr=asyncio.subprocess.DEVNULL)
                return await proc.wait()==0
            await self.wait_until(display_ready)
            await self.spawn('openbox','--sm-disable')
            view=int(os.environ.get('BROWSER_VNC_VIEW_PORT','5901'));control=int(os.environ.get('BROWSER_VNC_CONTROL_PORT','5902'))
            for port,readonly in [(view,True),(control,False)]:
                await self.spawn('x11vnc','-display',self.display,'-localhost','-rfbport',str(port),'-forever','-shared','-nopw','-nosel','-noxdamage',*(['-viewonly'] if readonly else []))
                async def ready():
                    try:
                        _,writer=await asyncio.wait_for(asyncio.open_connection('127.0.0.1',port),.2)
                        writer.close();await writer.wait_closed();return True
                    except (OSError,TimeoutError):return False
                await self.wait_until(ready)
            return self
        except BaseException:
            await self.__aexit__(None,None,None);raise

    async def __aexit__(self,*_):
        for process in reversed(self.processes):
            if process.returncode is None:
                with suppress(ProcessLookupError):process.terminate()
        for process in reversed(self.processes):
            try:await asyncio.wait_for(process.wait(),3)
            except TimeoutError:
                with suppress(ProcessLookupError):process.kill()
                await process.wait()
        self.processes.clear()

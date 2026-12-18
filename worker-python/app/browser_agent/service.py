"""Official A2A SDK transport with owner-scoped, resumable browser-use tasks."""
import asyncio
import contextvars
import hmac
import os
import tempfile
import json
import base64
import logging
from pathlib import Path
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass, field
from datetime import datetime, timezone

from a2a.server.agent_execution import AgentExecutor
from a2a.server.apps import A2AStarletteApplication
from a2a.server.request_handlers import DefaultRequestHandler
from a2a.server.tasks import InMemoryTaskStore
from a2a.types import AgentCapabilities, AgentCard, AgentSkill, Artifact, Part, TextPart, FilePart, FileWithBytes, TaskState, TaskStatus, Task
from a2a.utils import new_agent_text_message, new_task
from starlette.responses import JSONResponse
from starlette.requests import Request
from dotenv import load_dotenv

from .runtime import BrowserGoal, BrowserUseRuntime, model_settings
from .attachments import goal_dict
from .interaction import KINDS, BrowserTaskFailure

load_dotenv(Path(__file__).resolve().parents[2] / ".env", override=False)
os.environ.setdefault("ANONYMIZED_TELEMETRY", "false")
os.environ.setdefault("BROWSER_USE_CLOUD_SYNC", "false")
# Native CDP/WebSocket traffic stays on this host, never through a model proxy.
_local_bypass = ",".join(dict.fromkeys(filter(None, ["localhost", "127.0.0.1", "::1",
    *os.environ.get("NO_PROXY", "").split(","), *os.environ.get("no_proxy", "").split(",")])))
os.environ["NO_PROXY"] = os.environ["no_proxy"] = _local_bypass

owner = contextvars.ContextVar("browser_agent_owner", default="")
TERMINAL = {TaskState.completed, TaskState.failed, TaskState.canceled, TaskState.rejected}


def attach_component_delivery(task, root, actor):
    if task.status.state not in TERMINAL:
        return
    try:
        from .component_delivery import attach_delivery
        attach_delivery(task, root, actor)
        task.metadata.pop('componentDeliveryError', None)
    except (ValueError, OSError, KeyError, TypeError):
        # Do not lose an already verified business outcome if trace archiving
        # has a storage fault. The raw task receipt remains available.
        logging.getLogger(__name__).exception('Browser component delivery archive failed task=%s', task.id)
        task.metadata['componentDeliveryError'] = '执行记录归档暂不可用；原业务状态不变。'


class OwnerStore(InMemoryTaskStore):
    def __init__(self, root=None):
        super().__init__()
        self.root=Path(root) if root is not None else None
        if self.root is not None:
            self.root.mkdir(parents=True,exist_ok=True,mode=0o700)

    def path(self, task_id):
        import re
        if not isinstance(task_id,str) or not re.fullmatch(r'[a-f0-9-]{36}',task_id):
            raise ValueError('Invalid task')
        return self.root/(task_id+'.task.json')

    def request_path(self, request_key):
        from .procedure import digest
        return self.root/('request-'+digest([owner.get(),request_key])+'.json')

    async def lookup_request(self, request_key, spec):
        if self.root is None or not self.request_path(request_key).exists():
            return None
        from .procedure import digest
        record=json.loads(self.request_path(request_key).read_text())
        if record.get('owner')!=owner.get() or record.get('goalHash') not in {digest(goal_dict(spec)),digest(spec.model_dump())}:
            raise ValueError('An approved request cannot change its goal')
        task=await self.get(record['taskId'])
        if task is None:
            raise ValueError('原请求记录不完整，不会自动重新委派')
        return task

    async def save(self, task, context=None):
        existing = await super().get(task.id)
        if existing and existing.metadata.get("owner") != owner.get():
            raise ValueError("Task not found")
        if existing and (existing.status.timestamp or "") > (task.status.timestamp or ""):
            return
        task.metadata = {**(task.metadata or {}), "owner": owner.get()}
        task.metadata.pop("attachmentPayloads",None)
        for message in task.history or []:
            if message.metadata:message.metadata.pop("attachmentPayloads",None)
        if self.root is not None:
            from .finalization_jobs import persist
            path=self.path(task.id)
            if path.exists() and json.loads(path.read_text()).get('metadata',{}).get('owner')!=owner.get():
                raise ValueError('Task not found')
            if task.metadata.get('requestKey') and task.metadata.get('goalHash'):
                # Commit the request key first: an interruption between the two
                # writes cannot cause a repeated external dispatch.
                persist(self.request_path(task.metadata['requestKey']),{'owner':owner.get(),'taskId':task.id,'goalHash':task.metadata['goalHash']})
            persist(path,task.model_dump(mode='json',by_alias=True,exclude_none=True))
        await super().save(task.model_copy(deep=True))

    def recover(self, task):
        if task.status.state in TERMINAL:
            return task
        from .artifact_checkpoint import load_files
        history_root=self.root.parent
        draft_path=history_root/(task.id+'.draft.json')
        history_path=history_root/(task.id+'.json')
        draft=json.loads(draft_path.read_text()) if draft_path.exists() else {}
        if draft and draft.get('owner')!=owner.get():
            raise ValueError('Task not found')
        files=load_files(history_root/(task.id+'.artifacts.json'),owner.get())
        task.artifacts=[Artifact(artifact_id=f'file-{i}',name=f['name'],parts=[Part(root=FilePart(file=FileWithBytes(**f)))]) for i,f in enumerate(files)]
        state=TaskState.canceled
        text='执行服务已重启，原操作已停止；已有成果已保留，不会重复提交。'
        if draft.get('state') in {'SEALED','SOURCE_COMPLETE'} and history_path.exists():
            from .finalization import evidence
            from .procedure import digest
            history=json.loads(history_path.read_text())
            if draft.get('sourceHistoryHash')==digest(history):
                try:
                    evidence(history)
                    state=TaskState.completed
                    text='原业务已完成；后台继续保存固定工序，不重复执行网页操作。'
                    task.metadata['procedureState']='FINALIZING'
                    task.metadata.pop('procedureError',None)
                except ValueError:
                    pass
        if state==TaskState.canceled and (task.metadata.get('businessAttempt') or {}).get('submissionState')=='VERIFIED' and not task.metadata.get('manualOutcome'):
            # The verified business receipt was committed before compilation.
            # Losing the browser or compiler must not erase this outcome.
            state=TaskState.completed
            text='本轮业务结果已核验；执行服务重启，固定工序整理待恢复，不会重复提交。'
            task.metadata['procedureState']='NEEDS_REVIEW'
            task.metadata['procedureError']='工序整理中断；原业务成功凭据已保留。'
        if state==TaskState.canceled:
            task.metadata.update(partialResults=bool(files),procedureState='NOT_GENERATED',stopReason='service_shutdown')
        task.metadata.update(canFocus=False,interaction=None,remoteViewer={'available':False})
        attempt=task.metadata.get('businessAttempt') or {}
        task.metadata['sourceSubmissionState']='UNKNOWN' if task.metadata.get('manualOutcome') else attempt.get('submissionState','UNKNOWN')
        task.status=TaskStatus(state=state,message=new_agent_text_message(text),timestamp=datetime.now(timezone.utc).isoformat())
        attach_component_delivery(task,history_root,owner.get())
        return task

    async def get(self, task_id, context=None):
        task = await super().get(task_id)
        if task is None and self.root is not None:
            path=self.path(task_id)
            if path.exists():
                raw=json.loads(path.read_text())
                if raw.get('metadata',{}).get('owner')!=owner.get():
                    return None
                task=self.recover(Task.model_validate(raw))
                await self.save(task)
        if task and task.metadata.get("owner") == owner.get() and self.root is not None and task.status.state in TERMINAL:
            # The original A2A receipt stays immutable. A completed background
            # compilation becomes a separate script artifact on the same task.
            task = task.model_copy(deep=True)
            changed = False
            if not task.metadata.get('componentDelivery'):
                attach_component_delivery(task,self.root.parent,owner.get())
                changed = bool(task.metadata.get('componentDelivery'))
            procedure_path = self.root.parent/(task.id+'.procedure.json')
            if task.status.state == TaskState.completed and not task.metadata.get('procedure') and procedure_path.exists() and not task.metadata.get('verificationOnly'):
                try:
                    archived=json.loads(procedure_path.read_text())
                    if archived.get('owner')!=owner.get():raise ValueError('Task not found')
                    bundle=archived['bundle']
                    from .procedure import bind_procedure
                    bind_procedure(bundle,bundle['parameters'])
                    task.metadata['procedure']={k:bundle[k] for k in ('hash','parameters','engine','allowed_domains')}
                    task.metadata['procedure'].update(version=bundle.get('version',1),validation=bundle.get('validation',{}))
                    task.metadata['procedureState']='READY'
                    task.metadata.pop('procedureError',None)
                    encoded=base64.b64encode(json.dumps(bundle,ensure_ascii=False).encode()).decode()
                    task.artifacts=(task.artifacts or [])+[Artifact(artifact_id='component-procedure',name='browser-procedure.json',parts=[Part(root=FilePart(file=FileWithBytes(name='browser-procedure.json',mimeType='application/json',bytes=encoded)))])]
                    changed=True
                except (ValueError,OSError,KeyError,TypeError):
                    logging.getLogger(__name__).exception('Could not attach finalized browser procedure')
            if changed:await self.save(task)
        return task.model_copy(deep=True) if task and task.metadata.get("owner") == owner.get() else None

    async def evict_memory(self, task_id):
        """Durable task receipts remain authoritative; free only in-memory cache."""
        if self.root is not None and self.path(task_id).exists():
            await super().delete(task_id)

    async def delete(self, task_id, context=None):
        if await self.get(task_id):
            # Keep the durable request receipt so deletion cannot re-enable a
            # previously dispatched request key.
            await super().delete(task_id)
            if self.root is not None:
                self.path(task_id).unlink(missing_ok=True)


@dataclass
class Execution:
    task: object
    owner: str
    resume: asyncio.Event = field(default_factory=asyncio.Event)
    job: asyncio.Task | None = None
    prompt_id: int = 0
    cancel_reason: str = "runtime_cancelled"
    focus: object = None
    liveness: object = None
    interaction: dict = field(default_factory=dict)
    receipt: dict | None = None
    slot_active: bool = False
    takeover_requested: bool = False
    teaching: object = None
    teaching_active: bool = False
    replay: bool = False
    attachment_payloads: dict = field(default_factory=dict,repr=False)


class BrowserExecutor(AgentExecutor):
    def __init__(self, store, runtime=None):
        self.store = store
        self.runtime = runtime or BrowserUseRuntime()
        self.executions = {}
        self.requests = {}
        self.finished_slots = []
        self.lock = asyncio.Lock()
        self.execution_timeout = 3600
        self.human_timeout = 86400
        self.human_poll_interval = 10
        from .remote_view import RemoteView
        self.remote_view = RemoteView()
        self.desktop = os.environ.get("BROWSER_DESKTOP_SESSION") == "1" and "DATABUDDY_SERVER" not in os.environ
        self.slot = asyncio.Semaphore(1)
        self.slot_queue_limit = max(1,int(os.environ.get("BROWSER_SLOT_QUEUE_LIMIT","16")))
        self.slot_queue_timeout = max(60,int(os.environ.get("BROWSER_SLOT_QUEUE_TIMEOUT_SECONDS","1800")))
        if self.remote_view.enabled:
            os.environ.setdefault("DISPLAY",":99")
            self.human_timeout = max(60,int(os.environ.get("BROWSER_REMOTE_HANDOFF_TIMEOUT_SECONDS","1800")))

    async def status(self, execution, state, message):
        execution.task.status = TaskStatus(
            state=state, message=new_agent_text_message(message),
            timestamp=datetime.now(timezone.utc).isoformat(),
        )
        if self.remote_view.enabled and state != TaskState.input_required:
            await self.remote_view.revoke(execution.task.id, all_views=state in TERMINAL)
        execution.task.metadata = {**(execution.task.metadata or {}), "promptId": execution.prompt_id,
                                   "canFocus": state == TaskState.input_required and execution.focus is not None,
                                   "interaction": execution.interaction if state == TaskState.input_required else None}
        if self.desktop:
            execution.task.metadata["desktop"] = True
            execution.task.metadata["pauseRequested"] = execution.takeover_requested
        if self.remote_view.enabled:
            execution.task.metadata['remoteViewer'] = self.remote_view.status(execution)
        if execution.task.metadata.get("executionProgress"):
            from .execution_progress import present
            snapshot = present(execution.task.metadata["executionProgress"], state.value,
                               execution.interaction.get("kind", "INPUT"))
            execution.task.metadata["executionProgress"] = snapshot
            root = Path(os.environ.get("BROWSER_AGENT_DATA_DIR", ".local-runtime/browser-agent"))
            root.mkdir(parents=True, exist_ok=True)
            target = root / (execution.task.id + ".progress.json")
            temporary = target.with_suffix(".tmp")
            temporary.write_text(json.dumps({"owner": execution.owner, "progress": snapshot}, ensure_ascii=False))
            temporary.chmod(0o600)
            temporary.replace(target)
        if state in TERMINAL:
            root = self.store.root.parent if self.store.root is not None else Path(os.environ.get("BROWSER_AGENT_DATA_DIR", ".local-runtime/browser-agent"))
            root.mkdir(parents=True, exist_ok=True, mode=0o700)
            attach_component_delivery(execution.task, root, execution.owner)
        await self.store.save(execution.task)
        logging.getLogger(__name__).info("Browser task=%s state=%s prompt=%s reason=%s", execution.task.id, state.value, execution.prompt_id, execution.task.metadata.get("stopReason", ""))

    async def execute(self, context, event_queue):
        async with self.lock:
            task = context.current_task
            if task:
                execution = self.executions.get(task.id)
                if not execution or execution.owner != owner.get():
                    raise ValueError("任务已失效，请重新发起；不会自动重跑旧操作")
                metadata = context.message.metadata or {}
                if metadata.get("command") == "takeover":
                    local = self.desktop and execution.task.status.state == TaskState.working and not execution.takeover_requested
                    if not local and not self.remote_view.status(execution).get('canTakeover'):
                        raise ValueError("当前任务不能请求接管；请等待明确人工待办")
                    execution.takeover_requested = True
                    await self.status(execution, TaskState.working, "已请求接管，将在当前步骤安全结束后暂停")
                    await event_queue.enqueue_event(execution.task.model_copy(deep=True))
                    return
                if metadata.get("command") == "focus":
                    if execution.task.status.state != TaskState.input_required or not execution.focus:
                        raise ValueError("当前没有可接管的操作窗口")
                    await execution.focus()
                    await event_queue.enqueue_event(execution.task.model_copy(deep=True))
                    return
                if execution.task.status.state != TaskState.input_required or metadata.get("promptId") != execution.prompt_id:
                    raise ValueError("当前没有匹配的待处理输入，请刷新任务状态")
                expected = "approve" if execution.interaction.get("kind") == "APPROVAL" else "resume"
                if metadata.get("command", "resume") != expected:
                    raise ValueError("此操作需要对应的明确确认，不能用普通继续代替审批")
                execution.receipt = {"taskId": task.id, "promptId": execution.prompt_id,
                    "kind": execution.interaction["kind"], "decision": "approved" if expected == "approve" else "completed",
                    "request": execution.interaction["message"], "owner": execution.owner,
                    "confirmedAt": datetime.now(timezone.utc).isoformat()}
                await self.status(execution, TaskState.working, "正在核验人工操作结果" if execution.task.metadata.get("humanRecovery") else "正在继续处理")
                execution.resume.set()
            else:
                # Platform authorization to start a task, not a human submission receipt.
                metadata = context.message.metadata or {}
                if metadata.get("approved") is not True:
                    raise ValueError("Browser task requires explicit user approval")
                spec = BrowserGoal.model_validate(metadata.get("browserGoal"))
                from .attachments import decode_payloads
                attachment_payloads=decode_payloads(spec.attachment_manifest,metadata.get("attachmentPayloads"))
                request_key = metadata.get("requestKey")
                if not isinstance(request_key, str) or not request_key or len(request_key) > 128:
                    raise ValueError("A stable requestKey is required")
                key = (owner.get(), request_key)
                if key in self.requests:
                    previous, original = self.requests[key]
                    if original != spec:
                        raise ValueError("An approved request cannot change its goal")
                    await event_queue.enqueue_event(self.executions[previous].task.model_copy(deep=True))
                    return
                prior=await self.store.lookup_request(request_key,spec)
                if prior is not None:
                    await event_queue.enqueue_event(prior)
                    return
                if any(e.owner == owner.get() and e.task.status.state not in TERMINAL for e in self.executions.values()):
                    raise ValueError("请先完成或中止当前浏览器任务，避免操作多个窗口")
                if self.desktop and any(e.task.status.state not in TERMINAL for e in self.executions.values()):
                    raise ValueError("本机已有活动中的浏览器任务，请结束后再操作")
                if self.remote_view.enabled and sum(e.task.status.state not in TERMINAL for e in self.executions.values()) >= self.slot_queue_limit:
                    raise ValueError("浏览器执行资源已满，请稍后重试；任务尚未派发")
                model_settings()
                safe_metadata=dict(metadata);safe_metadata.pop("attachmentPayloads",None)
                task = new_task(context.message.model_copy(update={"metadata":safe_metadata}))
                from .procedure import digest
                task.metadata = {"owner": owner.get(), "engine": "browser-use", "url": spec.url, "approvalMode": spec.approval_mode,
                                 "requestKey":request_key,"goalHash":digest(goal_dict(spec)),"businessStageIds":[s.id for s in spec.business_stages]}
                if spec.verification_only:
                    task.metadata["verificationOnly"]=True
                execution = Execution(task, owner.get(), replay=bool(spec.replay_source or spec.verification_only),attachment_payloads=attachment_payloads)
                self.executions[task.id] = execution
                self.requests[key] = (task.id, spec)
                if self.remote_view.enabled:
                    await self.status(execution, TaskState.submitted, "正在等待独立浏览器环境")
                    execution.job = asyncio.create_task(self.run_in_slot(execution,spec))
                else:
                    await self.status(execution, TaskState.working, "正在打开网站")
                    execution.job = asyncio.create_task(self.run(execution, spec))
            await event_queue.enqueue_event(execution.task.model_copy(deep=True))

    async def run_in_slot(self, execution, spec):
        try:
            await asyncio.wait_for(self.slot.acquire(), self.slot_queue_timeout)
        except TimeoutError:
            execution.attachment_payloads.clear()
            execution.task.metadata['failureCode']='BROWSER_SLOT_QUEUE_TIMEOUT'
            await self.status(execution,TaskState.failed,"等待浏览器资源超时；本次未执行网页操作")
            return
        try:
            from .remote_view import DisplayLease
            async with DisplayLease():
                execution.slot_active=True
                try:
                    await self.status(execution,TaskState.working,"正在打开独立浏览器")
                    await self.run(execution,spec)
                finally:
                    execution.slot_active=False
                    await self.remote_view.revoke(execution.task.id,all_views=True)
        except asyncio.CancelledError:
            raise
        except Exception:
            logging.getLogger(__name__).exception("Browser display lease failed")
            await self.status(execution,TaskState.failed,"浏览器独立显示环境不可用；未启动新的网页操作")
        finally:
            execution.attachment_payloads.clear()
            self.slot.release()
            if execution.task.status.state in TERMINAL and self.store.root is not None:
                self.finished_slots.append(execution.task.id)
                while len(self.finished_slots)>32:
                    completed=self.finished_slots.pop(0)
                    previous=self.executions.get(completed)
                    if previous and previous.task.status.state in TERMINAL:
                        self.executions.pop(completed,None)
                        self.requests={key:value for key,value in self.requests.items() if value[0]!=completed}
                        await self.store.evict_memory(completed)

    async def run(self, execution, spec):
        deadline = None
        async def pause_at_boundary(recovery=None,prepare_eligible=False,result_review=False,replay_preparation=False):
            """Only runtime-confirmed idle action boundaries can grant control."""
            if not self.desktop and not self.remote_view.status(execution).get('available'):
                return None
            if not execution.takeover_requested and not recovery:
                return None
            execution.takeover_requested = False
            execution.task.metadata.pop('teachingResult', None)
            if result_review and not recovery:
                await human('本轮外部提交已尝试。现在只读查看现场；继续后仅核验真实结果，不再上传或发送。','RESULT_CHECK')
                return {'count':0,'unsupported':False}
            if recovery:
                execution.task.metadata['humanRecovery'] = {'reason': recovery, 'state': 'WAITING'}
            replay_prepare=bool(execution.replay and replay_preparation and prepare_eligible and not spec.read_only_recovery and not execution.task.metadata.get('manualOutcome'))
            review_only = (execution.replay and not replay_prepare) or spec.read_only_recovery or bool(execution.task.metadata.get('manualOutcome'))
            if execution.teaching and not review_only:
                try:
                    execution.teaching_active = await execution.teaching(True)
                except Exception:
                    execution.teaching_active = False
            prepare = bool(prepare_eligible and not review_only and (not recovery or replay_prepare))
            receipt=None
            try:
                receipt=await human(
                    ('你可以协助调整收件人、正文或定位控件。仅在确认没有人工上传、发送或提交时，点击“未上传或提交，继续准备”。交还后平台重新观察页面，外部操作需要明确确认。') if prepare else
                    (recovery + '。当前浏览器和草稿保留；请核对现场，完成后交还并核验。不会自动重复上传或提交。') if recovery else
                    ('已暂停核验，请人工查看当前页面。交还后仅继续只读核验，不自动提交。' if spec.verification_only or spec.read_only_recovery else
                     '固定工序已暂停，允许人工核对；交还后结束本次固定执行，不自动重放或提交剩余操作。' if review_only else
                     'Agent 已暂停。可示教普通页面导航；登录、输入或提交不会录入自动重放。完成后交还控制。'
                     if execution.teaching_active else 'Agent 已暂停。当前页面不支持安全示教，可人工操作后交还控制。'), 'PREPARE' if prepare else 'INPUT')
            finally:
                summary = {'count': 0, 'unsupported': True}
                if execution.teaching and not review_only:
                    try:
                        summary = await execution.teaching(False)
                    except Exception:
                        pass
                execution.teaching_active = False
                if prepare and isinstance(receipt,dict) and receipt.get('kind')=='PREPARE' and receipt.get('decision')=='completed':
                    summary['preparationConfirmed']=True
                    execution.task.metadata['supervisedPreparation']=True
                    if replay_prepare:
                        execution.task.metadata['adaptiveRecovery']=True
                        execution.task.metadata['assistedReplay']=True
                if not review_only:
                    execution.task.metadata['teachingResult'] = summary
                if recovery:
                    execution.task.metadata['humanRecovery'] = {'reason': recovery, 'state': 'VERIFYING'}
            return summary

        async def progress(message):
            if isinstance(message, dict):
                if message.get('safeBoundary') is True:
                    if execution.replay:
                        execution.task.metadata['replayPreparationEligible']=message.get('replayPreparation') is True
                    if message.get('message'):
                        await self.status(execution,TaskState.working,message['message'])
                    return await pause_at_boundary(message.get('recovery'),message.get('prepareEligible') is True,message.get('resultReview') is True,message.get('replayPreparation') is True)
                if 'manualOutcome' in message:
                    execution.task.metadata['manualOutcome'] = message['manualOutcome']
                    execution.task.metadata['sourceSubmissionState'] = 'UNKNOWN'
                    execution.task.metadata.pop('humanRecovery',None)
                    return await self.status(execution,TaskState.working,message['manualOutcome']['reason'])
                if 'recoveryResult' in message:
                    execution.task.metadata.pop('humanRecovery', None)
                    return await self.status(execution, TaskState.working, message['recoveryResult'])
                if 'attachmentCheckpoint' in message:
                    execution.task.metadata['attachmentCheckpoint'] = message['attachmentCheckpoint']
                    if 'businessAttempt' in message:
                        execution.task.metadata['businessAttempt']=message['businessAttempt']
                        execution.task.metadata['sourceSubmissionState']=message['businessAttempt']['submissionState']
                    message = '正在同步附件选择与核验状态'
                elif 'draftProgress' in message:
                    execution.task.metadata['draftProgress'] = message['draftProgress']
                    message = '正在同步构建工序草稿'
                else:
                    execution.task.metadata["executionProgress"] = message["executionProgress"]
                    from .execution_progress import present
                    message = present(message["executionProgress"], "working")["summary"]
            if message.startswith('网页操作已完成，正在自动总结'):
                execution.task.metadata['procedureState'] = 'FINALIZING'
                if deadline:
                    deadline.reschedule(asyncio.get_running_loop().time() + 260)
            await self.status(execution, TaskState.working, message)
            if message.startswith('浏览器 Agent 已处理'):
                return await pause_at_boundary()

        async def human(message, kind="INPUT"):
            if kind not in KINDS:
                raise ValueError("Unknown human interaction kind")
            if kind == "APPROVAL" and spec.approval_mode == "AUTO" and not execution.task.metadata.get("supervisedPreparation"):
                execution.task.metadata["policyApprovalCount"] = execution.task.metadata.get("policyApprovalCount", 0) + 1
                await progress("按自动执行设置继续处理本次任务")
                return {"kind": kind, "decision": "approved", "source": "execution_policy",
                        "taskId": execution.task.id, "owner": execution.owner,
                        "request": message, "scope": spec.goal}
            execution.takeover_requested=False
            execution.resume.clear()
            execution.prompt_id += 1
            execution.receipt = None
            execution.interaction = {"kind": kind, "message": message}
            await self.status(execution, TaskState.input_required, message)
            # Human wait is explicit, not model inactivity. Never auto-resume.
            remaining = max(0, deadline.when() - asyncio.get_running_loop().time()) if deadline and deadline.when() else None
            if deadline:
                deadline.reschedule(None)
            try:
                from .recovery import WindowDisconnected
                async with asyncio.timeout(self.human_timeout):
                    while not execution.resume.is_set():
                        try:
                            await asyncio.wait_for(execution.resume.wait(), self.human_poll_interval)
                        except TimeoutError:
                            if execution.liveness:
                                try:
                                    async with asyncio.timeout(5):
                                        alive = await execution.liveness()
                                except Exception:
                                    alive = False
                                if not alive:
                                    raise WindowDisconnected("操作窗口已断开，本轮已中断。请核对已执行的操作；不会自动重发。")
                if kind=='PREPARE' and execution.receipt and execution.receipt.get('decision')=='completed':
                    execution.task.metadata['supervisedPreparation']=True
                return execution.receipt
            except TimeoutError:
                # Ordinary tool errors can be retried by browser-use. Expired human
                # control must terminate the task, never let the agent proceed.
                execution.cancel_reason = "human_timeout"
                raise asyncio.CancelledError("Human handoff expired") from None
            finally:
                if deadline and remaining is not None:
                    deadline.reschedule(asyncio.get_running_loop().time() + remaining)

        try:
            history_root = Path(os.environ.get("BROWSER_AGENT_DATA_DIR", ".local-runtime/browser-agent"))
            history_root.mkdir(parents=True, exist_ok=True, mode=0o700)
            replay = None
            if spec.replay_source:
                # Platform requests carry the pinned, owner-checked resource. Local storage
                # remains a compatibility path for existing direct worker clients only.
                if spec.replay_bundle is not None:
                    replay = spec.replay_bundle
                else:
                    saved = json.loads((history_root / (spec.replay_source + ".procedure.json")).read_text())
                    if saved["owner"] != execution.owner:
                        raise ValueError("浏览器实现不属于当前账号")
                    replay = saved["bundle"]
                if replay.get("hash") != spec.replay_hash:
                    raise ValueError("浏览器实现不存在或版本不匹配")
                from .procedure import bind_procedure
                bind_procedure(replay, spec.parameters)
                from .attachments import validate_replay_manifest
                validate_replay_manifest(replay,spec.attachment_manifest)
                spec = BrowserGoal.model_validate({**spec.model_dump(), "url": replay["url"], "goal": replay["goal"], "allowed_domains": replay["allowed_domains"],
                                               "approval_mode": replay.get("approval_mode", "CONFIRM"),"business_stages":replay.get("business_stages",[])})
                execution.task.metadata["approvalMode"] = spec.approval_mode
            with tempfile.TemporaryDirectory(prefix="task-", dir=history_root) as workspace:
                from .recovery import profile_directory, profile_path, register_focus, register_liveness
                from .teaching import register_teaching
                teaching_token = register_teaching.set(lambda callback: setattr(execution, "teaching", callback))
                profile_token = profile_directory.set(profile_path(history_root, execution.owner, spec.url))
                focus_token = register_focus.set(lambda callback: setattr(execution, "focus", callback))
                liveness_token = register_liveness.set(lambda callback: setattr(execution, "liveness", callback))
                from .artifact_checkpoint import checkpoint_files, save_files, load_files
                artifact_path = history_root / (execution.task.id + ".artifacts.json")
                artifact_token = checkpoint_files.set(lambda files: save_files(artifact_path, execution.owner, files))
                from .live_draft import active_draft, LiveDraft
                draft = None if replay or spec.verification_only else LiveDraft(history_root/(execution.task.id+'.draft.json'), execution.owner, spec, history_root/(execution.task.id+'.json'))
                draft_token = active_draft.set(draft)
                from .attachments import active_payloads
                attachment_token=active_payloads.set(execution.attachment_payloads)
                try:
                    async with asyncio.timeout(self.execution_timeout) as deadline:
                        from .read_only_recovery import is_read_only_bundle,requires_current_selection,RECOVERABLE
                        async def adaptive_read():
                            # One fresh, scope-limited read-only attempt in the same task.
                            execution.task.metadata['adaptiveRecovery']=True
                            execution.task.metadata['executionProgress']={'version':1,'phases':[{'id':'read','title':'读取当前资料','status':'RUNNING','completed':0,'total':1},
                                {'id':'verify','title':'核验结果','status':'PENDING','completed':0,'total':1}],
                                'currentPhase':'read','completedActions':0,'totalActions':1,'submissionState':'NOT_STARTED','verificationState':'PENDING'}
                            await progress('正在按已固化业务目标重新获取本轮数据，避免复用旧页面位置')
                            recovered=Path(workspace)/'recovery';recovered.mkdir()
                            current=spec.model_copy(update={'replay_source':None,'replay_hash':None,'replay_bundle':None,'read_only_recovery':True})
                            outcome=await self.runtime.run(current,recovered,progress,human)
                            if isinstance(outcome,dict) and not outcome.get('partial'):
                                outcome['adaptiveRecovery']=True
                                outcome['procedureState']='RECOVERY_SUCCEEDED'
                                snapshot=execution.task.metadata['executionProgress']
                                snapshot['phases'][0].update(status='SUCCEEDED',completed=1)
                                snapshot['currentPhase']='verify';snapshot['completedActions']=1
                            return outcome
                        if replay and requires_current_selection(replay):
                            result=await adaptive_read()
                        else:
                            try:
                                result=await self.runtime.run(spec,workspace,progress,human,replay=replay) if replay else await self.runtime.run(spec,workspace,progress,human)
                            except BrowserTaskFailure as failure:
                                if replay and is_read_only_bundle(replay) and failure.code in RECOVERABLE:
                                    result=await adaptive_read()
                                elif replay and failure.code=='REPLAY_PREPARATION_REPLAN':
                                    # Only the runtime can issue this typed failure after
                                    # checking actual action receipts BEFORE dispatch. One
                                    # fresh plan with the same approved scope and inputs;
                                    # no retry after a fill, upload or write in flight.
                                    execution.task.metadata['adaptiveRecovery']=True
                                    await progress('旧页面路径已失效，本轮尚未填写、上传或提交；正在按原业务目标重新规划准备')
                                    recovered=Path(workspace)/'recovery';recovered.mkdir()
                                    current=spec.model_copy(update={'replay_source':None,'replay_hash':None,'replay_bundle':None})
                                    recovery_draft=LiveDraft(history_root/(execution.task.id+'.recovery.draft.json'),execution.owner,current,history_root/(execution.task.id+'.recovery.json'))
                                    recovery_token=active_draft.set(recovery_draft)
                                    try:
                                        result=await self.runtime.run(current,recovered,progress,human)
                                        if isinstance(result,dict) and not result.get('partial'):
                                            result['adaptiveRecovery']=True
                                            # Save candidate evidence, not a verified replay
                                            # of the old immutable definition.
                                            candidate=result.pop('procedure',None)
                                            if candidate:result['procedureCandidate']=candidate
                                            result['procedureState']='RECOVERY_SUCCEEDED'
                                    finally:
                                        active_draft.reset(recovery_token)
                                        recovery_history=recovered/'history.json'
                                        if recovery_history.exists():
                                            from .finalization_jobs import persist
                                            persist(history_root/(execution.task.id+'.recovery.json'),json.loads(recovery_history.read_text()))
                                else:raise
                finally:
                    active_payloads.reset(attachment_token)
                    execution.attachment_payloads.clear()
                    active_draft.reset(draft_token)
                    checkpoint_files.reset(artifact_token)
                    register_teaching.reset(teaching_token)
                    execution.teaching = None
                    execution.teaching_active = False
                    profile_directory.reset(profile_token)
                    register_focus.reset(focus_token)
                    register_liveness.reset(liveness_token)
                    execution.focus = None
                    execution.liveness = None
                    try:
                        retained = load_files(artifact_path, execution.owner)
                    except (OSError, ValueError, KeyError):
                        logging.getLogger(__name__).exception("Could not load retained browser artifacts")
                        retained = []
                    if retained:
                        execution.task.artifacts = [Artifact(artifact_id=f"file-{index}", name=file["name"],
                            parts=[Part(root=FilePart(file=FileWithBytes(**file)))]) for index, file in enumerate(retained)]
                    checkpoint = Path(workspace) / "checkpoint.json"
                    if checkpoint.exists():
                        target = history_root / (execution.task.id + ".checkpoint.json")
                        target.write_bytes(checkpoint.read_bytes())
                        target.chmod(0o600)
                    assistance=Path(workspace)/'assistance.json'
                    if assistance.exists():
                        from .finalization_jobs import persist
                        record=json.loads(assistance.read_text())
                        persist(history_root/(execution.task.id+'.assistance.json'),{'owner':execution.owner,**record})
                        execution.task.metadata['assistanceRecord']=record
                    history = Path(workspace) / "history.json"
                    if history.exists():
                        target = history_root / (execution.task.id + ".json")
                        from .finalization_jobs import persist
                        persist(target,json.loads(history.read_text()))
                        if not spec.replay_source:
                            from .execution_progress import source_submission_state
                            try:
                                submission = source_submission_state(json.loads(history.read_text()))
                                if execution.task.metadata.get('manualOutcome'):
                                    submission='UNKNOWN'
                                if draft and submission=='NOT_STARTED' and any(d['effect']=='write' and d['state'] in {'DISPATCHING','UNCERTAIN','SUCCEEDED'} for d in draft.state['dispatches']):
                                    submission='UNKNOWN'
                                if not execution.task.metadata.get('businessAttempt') or execution.task.metadata.get('manualOutcome'):
                                    execution.task.metadata['sourceSubmissionState'] = submission
                            except (ValueError, TypeError, OSError):
                                execution.task.metadata['sourceSubmissionState'] = 'UNKNOWN'
                text = result["text"] if isinstance(result, dict) else result
                execution.task.artifacts = [Artifact(
                    artifact_id="result", name="浏览器任务结果", parts=[Part(root=TextPart(text=text))],
                )]
                if isinstance(result, dict):
                    from .finalization import REVISION
                    execution.task.metadata['procedureCompilerRevision'] = REVISION
                    execution.task.metadata['procedureState'] = result.get('procedureState', 'NEEDS_REVIEW')
                    if result.get("procedure"):
                        bundle = result["procedure"]
                        target = history_root / (execution.task.id + ".procedure.json")
                        target.write_text(json.dumps({"owner": execution.owner, "bundle": bundle}, ensure_ascii=False))
                        target.chmod(0o600)
                        execution.task.metadata["procedure"] = {"hash": bundle["hash"], "parameters": bundle["parameters"], "engine": bundle["engine"],
                                                               "allowed_domains": bundle["allowed_domains"], 'version': bundle.get('version', 1),
                                                               'validation': bundle.get('validation', {})}
                        execution.task.metadata['procedureState'] = 'READY'
                        result.setdefault("files", []).append({"name": "browser-procedure.json", "mimeType": "application/json",
                            "bytes": base64.b64encode(json.dumps(bundle, ensure_ascii=False).encode()).decode()})
                    if result.get("procedureError"):
                        execution.task.metadata["procedureError"] = result["procedureError"]
                    if result.get('procedureCandidate'):
                        candidate = result['procedureCandidate']
                        target = history_root / (execution.task.id + '.candidate.json')
                        target.write_text(json.dumps({'owner': execution.owner, 'candidate': candidate}, ensure_ascii=False))
                        target.chmod(0o600)
                        result.setdefault('files', []).append({'name': 'browser-procedure-candidate.json', 'mimeType': 'application/json',
                            'bytes': base64.b64encode(json.dumps(candidate, ensure_ascii=False).encode()).decode()})
                    for index, file in enumerate(result.get("files", [])):
                        execution.task.artifacts.append(Artifact(artifact_id=f"file-{index}", name=file["name"],
                            parts=[Part(root=FilePart(file=FileWithBytes(**file)))]))
                if isinstance(result,dict) and not result.get('partial') and result.get('procedureState')=='FINALIZING' and not result.get('procedure'):
                    try:
                        from .finalization_jobs import request_finalization
                        from .runtime import finalization_model
                        await request_finalization(history_root,execution.task.id,execution.owner,spec,finalization_model)
                        execution.task.metadata.pop('procedureError',None)
                    except (ValueError,OSError,KeyError) as error:
                        execution.task.metadata['procedureState']='NEEDS_REVIEW'
                        execution.task.metadata['procedureError']=str(error)
                if execution.task.metadata.get('procedureError'):
                    text = ('【平台核验】本次网页操作已完成，但可重放工序尚未固化：'
                            + execution.task.metadata['procedureError']
                            + '。下方文字是 Agent 的执行说明，附件不等于已发布的可执行脚本。\n\n' + text)
                if isinstance(result, dict) and result.get("partial"):
                    execution.task.metadata["partialResults"] = True
                    execution.task.metadata["failureCode"] = result.get("failureCode", "OUTCOME_NOT_VERIFIED")
                    await self.status(execution, TaskState.failed, "部分完成，已保留本轮成果；剩余事项未完成。\n\n" + text)
                else:
                    await self.status(execution, TaskState.completed, text)
        except asyncio.CancelledError:
            if execution.task.artifacts:
                execution.task.metadata["partialResults"] = True
                execution.task.metadata["procedureState"] = "NOT_GENERATED"
            execution.task.metadata["stopReason"] = execution.cancel_reason
            message = {
                "human_timeout": f"等待人工操作超过{self.human_timeout // 60}分钟，任务已停止。请先核对网站结果，再决定是否重新执行。",
                "cancel_requested": "已停止执行。已提交的操作不会撤回，请核对网站结果。",
                "service_shutdown": "执行服务已关闭，任务被中断。请先核对网站结果。",
            }.get(execution.cancel_reason, "执行过程被中断，请先核对网站结果；系统不会自动重复提交。")
            await self.status(execution, TaskState.canceled, message)
        except Exception as exc:
            if execution.task.artifacts:
                execution.task.metadata["partialResults"] = True
                execution.task.metadata["procedureState"] = "NOT_GENERATED"
            from .recovery import WindowDisconnected
            import logging
            logging.getLogger(__name__).exception("Browser task %s failed", execution.task.id)
            execution.task.metadata["failureCode"] = exc.code if isinstance(exc, BrowserTaskFailure) else type(exc).__name__
            from .profile_lease import STARTUP_FAILURE_CODES
            if isinstance(exc, BrowserTaskFailure) and exc.code in STARTUP_FAILURE_CODES:
                # These failures occur before the first navigation or action dispatch.
                execution.task.metadata["sourceSubmissionState"] = "NOT_STARTED"
            if (execution.task.metadata.get('businessAttempt') or {}).get('submissionState')=='VERIFIED' and not execution.task.metadata.get('manualOutcome'):
                execution.task.metadata.pop('partialResults',None)
                execution.task.metadata.pop('failureCode',None)
                execution.task.metadata['procedureState']='NEEDS_REVIEW'
                execution.task.metadata['procedureError']='业务核验后整理服务中断，已有成功结果保留；只恢复整理。'
                await self.status(execution,TaskState.completed,'本轮业务结果已经核验成功；固定工序整理待恢复，不会重复提交。')
            else:
                await self.status(execution, TaskState.failed, str(exc) if isinstance(exc, (WindowDisconnected, BrowserTaskFailure)) else "浏览器任务未完成（" + type(exc).__name__ + "），请检查服务日志；不要重复提交。")

    async def cancel(self, context, event_queue):
        execution = self.executions.get(context.task_id)
        if not execution or execution.owner != owner.get():
            raise ValueError("Task not found")
        if execution.task.status.state not in TERMINAL and execution.job:
            execution.cancel_reason = "cancel_requested"
            execution.job.cancel()
            with suppress(asyncio.CancelledError):
                await execution.job
            if execution.task.status.state not in TERMINAL:
                await self.status(execution, TaskState.canceled, "任务已中止")
        await event_queue.enqueue_event(execution.task.model_copy(deep=True))


class BrowserRequestHandler(DefaultRequestHandler):
    """Deduplicate before the SDK allocates a new task/context identifier."""
    def __init__(self, agent_executor, task_store):
        super().__init__(agent_executor=agent_executor, task_store=task_store)
        self.browser_executor = agent_executor
        self.browser_store = task_store
        self.dispatch_lock = asyncio.Lock()

    async def on_message_send(self, params, context=None):
        async with self.dispatch_lock:
            metadata = params.message.metadata or {}
            key = (owner.get(), metadata.get("requestKey"))
            if not params.message.task_id and isinstance(key[1], str) and key in self.browser_executor.requests:
                task_id, spec = self.browser_executor.requests[key]
                if metadata.get("approved") is not True or BrowserGoal.model_validate(metadata.get("browserGoal")) != spec:
                    raise ValueError("An approved request cannot change its goal")
                return await self.browser_store.get(task_id)
            if not params.message.task_id and isinstance(key[1],str) and metadata.get('approved') is True:
                prior=await self.browser_store.lookup_request(key[1],BrowserGoal.model_validate(metadata.get('browserGoal')))
                if prior is not None:
                    return prior
            return await super().on_message_send(params, context)


store = OwnerStore(Path(os.environ.get('BROWSER_AGENT_DATA_DIR','.local-runtime/browser-agent'))/'tasks')
executor = BrowserExecutor(store)
card = AgentCard(
    name="FinFlow Browser Agent", description="Delegated browser-use tasks with human handoff",
    url=os.environ.get("BROWSER_AGENT_URL", "http://127.0.0.1:8003"), version="1.0.0",
    capabilities=AgentCapabilities(streaming=False),
    default_input_modes=["text/plain"], default_output_modes=["text/plain"],
    skills=[AgentSkill(id="browser-task", name="Operate a website", description="Execute an approved website task", tags=["browser-use"])],
)
sdk_app = A2AStarletteApplication(agent_card=card, http_handler=BrowserRequestHandler(
    agent_executor=executor, task_store=store,
)).build()


@asynccontextmanager
async def lifespan(_):
    yield
    for execution in executor.executions.values():
        execution.cancel_reason = "service_shutdown"
    from .finalization_jobs import jobs as finalization_jobs
    jobs = [execution.job for execution in executor.executions.values() if execution.job and not execution.job.done()]
    jobs.extend(finalization_jobs.values())
    for job in jobs:
        job.cancel()
    await asyncio.gather(*jobs, return_exceptions=True)


sdk_app.router.lifespan_context = lifespan


async def app(scope, receive, send):
    if scope["type"] == "websocket" and scope.get('path') == '/viewer/socket':
        from starlette.websockets import WebSocket
        headers=dict(scope.get('headers',[])); secret=os.environ.get('BROWSER_AGENT_TOKEN','')
        actor=headers.get(b'x-finflow-owner',b'').decode()
        from urllib.parse import parse_qs
        query=parse_qs(scope.get('query_string',b'').decode())
        execution=executor.executions.get(query.get('taskId',[''])[0])
        if len(secret)<32 or not hmac.compare_digest(headers.get(b'authorization',b'').decode(),'Bearer '+secret) or not actor or not execution or execution.owner!=actor:
            await WebSocket(scope,receive=receive,send=send).close(code=1008);return
        try: prompt=int(query.get('promptId',['0'])[0])
        except ValueError: await WebSocket(scope,receive=receive,send=send).close(code=1008);return
        return await executor.remote_view.serve(scope,receive,send,execution,query.get('mode',['view'])[0],prompt)
    if scope["type"] != "http":
        return await sdk_app(scope, receive, send)
    headers = dict(scope.get("headers", []))
    if scope.get("path") == "/health":
        return await JSONResponse({"status": "ok", "engine": "browser-use", "protocol": "a2a",
            "capabilities": ["archived-replay-v1","project-attachments-v1","attachment-evidence-v2","read-only-verification-v1","component-delivery-v1"] if "replay_bundle" in BrowserGoal.model_fields else []})(scope, receive, send)
    secret = os.environ.get("BROWSER_AGENT_TOKEN", "")
    supplied = headers.get(b"authorization", b"").decode()
    actor = headers.get(b"x-finflow-owner", b"").decode()
    if len(secret) < 32 or not hmac.compare_digest(supplied, "Bearer " + secret) or not actor:
        return await JSONResponse({"error": "Unauthorized"}, status_code=403)(scope, receive, send)
    token = owner.set(actor)
    try:
        if scope.get('path')=='/viewer/status' and scope.get('method')=='POST':
            data=await Request(scope,receive).json(); task_id=data.get('taskId',''); execution=executor.executions.get(task_id)
            info=executor.remote_view.status(execution) if execution and execution.owner==actor else {'available':False}
            if not execution:
                try:
                    saved=await executor.store.get(task_id)
                    if saved:info['state']=saved.status.state.value
                except (ValueError,OSError):pass
            return await JSONResponse(info)(scope,receive,send)
        if scope.get("path") == "/procedures/source-assessment" and scope.get("method") == "POST":
            # The authenticated Java caller checks the durable task owner/session.
            # Return only a classification, never the contents of the archived record.
            import re
            data = await Request(scope, receive).json()
            task_id = data.get('taskId', '')
            if not isinstance(task_id, str) or not re.fullmatch(r'[a-f0-9-]{36}', task_id):
                return await JSONResponse({'error': 'Invalid task'}, status_code=400)(scope, receive, send)
            root = Path(os.environ.get('BROWSER_AGENT_DATA_DIR', '.local-runtime/browser-agent'))
            try:
                for suffix in ('.artifacts.json', '.candidate.json', '.procedure.json', '.finalization.json', '.draft.json'):
                    manifest = root / (task_id + suffix)
                    if manifest.exists() and json.loads(manifest.read_text()).get('owner') != actor:
                        return await JSONResponse({'error': 'Task not found'}, status_code=404)(scope, receive, send)
                from .execution_progress import source_submission_state
                history = json.loads((root / (task_id + '.json')).read_text())
                state = source_submission_state(history)
                draft_path=root/(task_id+'.draft.json')
                if draft_path.exists() and any(d.get('effect')=='write' and d.get('state') in {'DISPATCHING','UNCERTAIN','SUCCEEDED'}
                        for d in json.loads(draft_path.read_text()).get('dispatches',[])) and state=='NOT_STARTED':
                    state='UNKNOWN'
            except (OSError, ValueError, TypeError, KeyError):
                state = 'UNKNOWN'
            return await JSONResponse({'submissionState': state})(scope, receive, send)
        if scope.get("path") == "/procedures/progress" and scope.get("method") == "POST":
            # Internal read-only endpoint. The platform checks the durable owner,
            # session and run before supplying a historical task's exact bundle.
            data = await Request(scope, receive).json()
            import re
            task_id = data.get("taskId", "")
            if not re.fullmatch(r"[a-f0-9-]{36}", task_id):
                return await JSONResponse({"error": "Invalid task"}, status_code=400)(scope, receive, send)
            root = Path(os.environ.get("BROWSER_AGENT_DATA_DIR", ".local-runtime/browser-agent"))
            path = root / (task_id + ".progress.json")
            snapshot = {}
            if path.exists():
                record = json.loads(path.read_text())
                if record.get("owner") != actor:
                    return await JSONResponse({"error": "Task not found"}, status_code=404)(scope, receive, send)
                snapshot = record["progress"]
            elif data.get("state") in {"completed", "canceled", "failed", "rejected"}:
                checkpoint = root / (task_id + ".checkpoint.json")
                if checkpoint.exists() and isinstance(data.get("bundle"), dict):
                    from .execution_progress import historical_progress
                    snapshot = historical_progress(data["bundle"], json.loads(checkpoint.read_text()), data["state"])
            return await JSONResponse(snapshot)(scope, receive, send)
        if scope.get("path") in {"/procedures/validate", "/procedures/repair"} and scope.get("method") == "POST":
            data = await Request(scope, receive).json()
            try:
                from .procedure import bind_procedure
                bundle = data["bundle"]
                if scope["path"] == "/procedures/repair":
                    from .page_repair import repair_pages
                    import re
                    task_id = data.get("taskId", "")
                    if not re.fullmatch(r"[a-f0-9-]{36}", task_id):
                        raise ValueError("Invalid task")
                    root = Path(os.environ.get("BROWSER_AGENT_DATA_DIR", ".local-runtime/browser-agent"))
                    record = json.loads((root / (task_id + ".procedure.json")).read_text())
                    if record["owner"] != actor or record["bundle"]["hash"] != bundle.get("hash"):
                        raise ValueError("原脚本不属于当前账号或版本已变化")
                    history = json.loads((root / (task_id + ".json")).read_text())
                    from .outcome_archive import load_outcomes
                    bundle = repair_pages(bundle, history, load_outcomes(root, task_id, actor, history))
                    return await JSONResponse(bundle)(scope, receive, send)
                bind_procedure(bundle, bundle.get("parameters", {}))
                from .page_dependencies import REVISION
                return await JSONResponse({"status": "passed", "revision": REVISION})(scope, receive, send)
            except (ValueError, KeyError, TypeError, FileNotFoundError) as error:
                message = str(error) if isinstance(error, ValueError) else "脚本或原始凭据不完整，不能发布或执行"
                return await JSONResponse({"error": message}, status_code=422)(scope, receive, send)
        if scope.get("path") == "/procedures/export" and scope.get("method") == "POST":
            # Only the authenticated platform calls this after checking its durable
            # task owner and completed result. Used to adopt pre-upgrade histories.
            data = await Request(scope, receive).json()
            task_id = data.get("taskId", "")
            import re
            if not re.fullmatch(r"[a-f0-9-]{36}", task_id):
                return await JSONResponse({"error": "Invalid task"}, status_code=400)(scope, receive, send)
            root = Path(os.environ.get("BROWSER_AGENT_DATA_DIR", ".local-runtime/browser-agent"))
            path = root / (task_id + ".procedure.json")
            try:
                saved=await executor.store.get(task_id)
                if saved and (saved.metadata or {}).get("verificationOnly"):
                    raise ValueError("只读核验任务不能发布原业务工序")
                if path.exists():
                    record = json.loads(path.read_text())
                    if record["owner"] != actor:
                        raise ValueError("Task not found")
                    bundle = record["bundle"]
                else:
                    from .finalization_jobs import request_finalization
                    from .runtime import finalization_model
                    # Use the actual owner-bound normalized goal persisted at
                    # dispatch. Planner arguments can contain Java-side resource
                    # references and stage IDs that are not BrowserGoal fields.
                    from .finalization_jobs import archived_goal
                    spec = archived_goal(root, task_id, actor, data["goal"], BrowserGoal)
                    pending = await request_finalization(root, task_id, actor, spec, finalization_model, retry=data.get('retry') is True)
                    return await JSONResponse(pending, status_code=202)(scope, receive, send)
                from .procedure import bind_procedure
                bind_procedure(bundle, bundle.get("parameters", {}))
                return await JSONResponse(bundle)(scope, receive, send)
            except (ValueError, FileNotFoundError) as error:
                return await JSONResponse({"error": str(error)}, status_code=422)(scope, receive, send)
        await sdk_app(scope, receive, send)
    finally:
        owner.reset(token)

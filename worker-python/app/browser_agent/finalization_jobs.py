"""Nonblocking, owner-scoped finalization of already completed archived histories."""
import asyncio
import json
import time
from pathlib import Path

from .finalization import REVISION, finalize_procedure, finalization_error
from .procedure import digest

jobs = {}


def persist(path, value):
    temporary = path.with_suffix(path.suffix + '.tmp')
    temporary.write_text(json.dumps(value, ensure_ascii=False))
    temporary.chmod(0o600)
    temporary.replace(path)


def archived_goal(root,task_id,actor,requested,goal_type):
    """Use immutable dispatch scope, never reconstruct attachment bindings from planner input."""
    draft_path=root/(task_id+'.draft.json')
    if not draft_path.exists():
        return goal_type.model_validate(requested)
    draft=json.loads(draft_path.read_text())
    if draft.get('owner')!=actor:raise ValueError('Task not found')
    if not draft.get('goal'):return goal_type.model_validate(requested)
    original=goal_type.model_validate(draft['goal'])
    if not isinstance(requested,dict) or requested.get('url')!=original.url or requested.get('goal')!=original.goal:
        raise ValueError('原任务目标已变化，不能使用旧记录发布')
    return original


async def request_finalization(root: Path, task_id, actor, spec, model_factory, *, retry=False):
    state_path = root / (task_id + '.finalization.json')
    key = (str(root.resolve()), actor, task_id)
    draft_path = root / (task_id + '.draft.json')
    draft = json.loads(draft_path.read_text()) if draft_path.exists() else {}
    if draft and draft.get('owner') != actor:
        raise ValueError('Task not found')
    if draft.get('goal'):
        original=type(spec).model_validate(draft['goal'])
        if original.url!=spec.url or original.goal!=spec.goal:
            raise ValueError('原任务目标已变化，不能使用旧记录发布')
        # Preserve the actual normalized authorization/confirmation policy used
        # at first execution, rather than re-deriving it from old planner args.
        spec=original
    from .attachments import goal_dict
    scope = digest(goal_dict(spec))
    previous = json.loads(state_path.read_text()) if state_path.exists() else {}
    if previous and previous.get('owner') != actor:
        raise ValueError('Task not found')
    # The platform authenticates the durable task owner; also check available local evidence.
    candidate_path = root / (task_id + '.candidate.json')
    if candidate_path.exists() and json.loads(candidate_path.read_text()).get('owner') != actor:
        raise ValueError('Task not found')
    same = previous.get('revision') == REVISION and previous.get('goalHash') == scope
    attempts = previous.get('attempts', 0) if same else 0
    if same and previous.get('state') == 'failed' and not retry:
        if attempts >= (5 if draft and previous.get('retryable') else 2):
            raise ValueError(previous['error'])
        if time.time() < previous.get('nextRetryAt', 0):
            return {'status': 'finalizing'}
    if retry:
        attempts = 0
    if key in jobs and not jobs[key].done():
        return {'status':'finalizing'}
    history = json.loads((root / (task_id + '.json')).read_text())
    if any(d.get('effect')=='write' and d.get('state') in {'DISPATCHING','UNCERTAIN'} for d in draft.get('dispatches',[])):
        raise ValueError('实时执行日志存在未确认的对外操作，不能自动发布')
    from .outcome_archive import load_outcomes
    outcomes = load_outcomes(root, task_id, actor, history)
    # Evidence failures are deterministic: return the actual blocker immediately,
    # rather than queueing another model attempt against an unusable history.
    from .finalization import evidence
    try:
        _,writes=evidence(history, outcomes)
        if draft and writes and draft.get('businessVerification')!='independent_verifier_passed':
            raise ValueError('对外操作缺少独立业务结果核验，不能发布')
    except ValueError as error:
        persist(state_path, {'owner':actor, 'revision':REVISION, 'goalHash':scope, 'state':'failed', 'attempts':2, 'error':str(error)})
        raise
    proposal_path = root / (task_id + '.proposal.json')
    proposal_record = json.loads(proposal_path.read_text()) if proposal_path.exists() else {}
    proposal = proposal_record.get('checkpoint') if (proposal_record.get('owner') == actor
                  and proposal_record.get('goalHash') == scope
                  and proposal_record.get('historyHash') == digest(history)) else None
    if (not proposal and draft.get('goalHash')==scope and draft.get('sourceHistoryHash')==digest(history)
            and draft.get('candidate')):
        proposal={'proposal':draft['candidate'],'error':draft.get('issue') or '校验实时草稿并保持完整业务目标'}
    if draft.get('state')=='SEALED' and draft.get('goalHash')==scope and draft.get('sourceHistoryHash')==digest(history):
        from .procedure import bind_procedure
        bundle=draft['bundle']
        bind_procedure(bundle,bundle['parameters'])
        if bundle.get('validation',{}).get('sourceExecution')!='succeeded':
            raise ValueError('实时草稿没有成功业务凭据')
        persist(root/(task_id+'.procedure.json'),{'owner':actor,'bundle':bundle})
        persist(state_path,{'owner':actor,'revision':REVISION,'goalHash':scope,'state':'completed','hash':bundle['hash']})
        return {'status':'finalizing'}  # next export reads atomically persisted bundle
    last_validation = (proposal or {}).get('error', '')
    def checkpoint(value):
        nonlocal last_validation
        last_validation = value.get('error', '')
        persist(proposal_path, {'owner':actor, 'goalHash':scope, 'historyHash':digest(history), 'checkpoint':value})
    state = {'owner':actor, 'revision':REVISION, 'goalHash':scope, 'state':'finalizing', 'attempts': attempts + 1}
    persist(state_path, state)

    async def run():
        try:
            async with asyncio.timeout(240):
                bundle = await finalize_procedure(history, spec, previous=proposal, checkpoint=checkpoint, outcomes=outcomes, model_factory=model_factory)
            persist(root / (task_id + '.procedure.json'), {'owner':actor,'bundle':bundle})
            persist(state_path, {**state,'state':'completed','hash':bundle['hash']})
        except asyncio.CancelledError:
            # A service restart can resume compilation; no browser actions exist in this job.
            persist(state_path, {**state,'state':'interrupted'})
            raise
        except Exception as error:
            reason = finalization_error(error, last_validation)
            import logging
            logging.getLogger(__name__).warning('Finalization task=%s failure=%s reason=%s', task_id, type(error).__name__, reason[:1400])
            persist(state_path, {**state,'state':'failed','error':reason,'retryable':not isinstance(error,ValueError),
                                 'nextRetryAt':time.time() + (min(120,30*2**min(attempts,2)) if draft else 30)})
        finally:
            jobs.pop(key, None)
    jobs[key] = asyncio.create_task(run())
    return {'status':'finalizing'}

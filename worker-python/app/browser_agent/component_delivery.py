"""Terminal A2A handoff from the component that actually operated the browser.

The private draft and raw SDK history stay with the owner-scoped browser worker.
Only recorded action identities, receipt states and hashes cross the boundary;
no page text, input values, screenshots, credentials or attachment bytes.
A validated draft is not an executable procedure or proof of business success.
"""
import base64
import hashlib
import json
import re
from pathlib import Path

from .finalization_jobs import persist
from .procedure import digest

NAME = 'browser-procedure-handoff.json'
FORMAT = 'browser-component-delivery-v1'
STATES = {'DISPATCHING', 'SUCCEEDED', 'FAILED', 'REJECTED', 'UNCERTAIN'}


def _read(path):
    if not path.exists():
        return {}
    value = json.loads(path.read_text())
    if not isinstance(value, dict):
        raise ValueError('Invalid execution record')
    return value


def _tool(value):
    return value if isinstance(value, str) and re.fullmatch(r'[a-zA-Z0-9_]{1,100}', value) else 'unknown'


def build_delivery(root, task_id, actor, state, metadata):
    root = Path(root)
    if not re.fullmatch(r'[a-f0-9-]{36}', task_id):
        raise ValueError('Invalid task')
    path = root / (task_id + '.handoff.json')
    previous = _read(path)
    if previous:
        if previous.get('owner') != actor:
            raise ValueError('Task not found')
        # The terminal receipt is immutable; later compilation is a separate
        # versioned procedure artifact, not an amendment to the original run.
        if previous['delivery']['execution']['state'] != state:
            raise ValueError('Terminal receipt state changed')
        return previous['delivery']
    draft = _read(root / (task_id + '.draft.json'))
    if draft and draft.get('owner') != actor:
        raise ValueError('Task not found')
    # The SDK history is private and tied to this owner by the task store.
    history = _read(root / (task_id + '.json'))
    observed_steps = []
    for number, step in enumerate(history.get('history', []), 1):
        actions = (step.get('model_output') or {}).get('action', [])
        results = step.get('result', [])
        for index, action in enumerate(actions):
            result = results[index] if index < len(results) else None
            observed_steps.append({'source': f'{number}:{index}', 'tool': _tool(next(iter(action), 'unknown')),
                'state': 'UNCONFIRMED' if result is None else 'FAILED' if result.get('error') else 'RETURNED',
                'argumentHash': digest(action)})
    dispatches = [{'id': d['id'], 'tool': _tool(d.get('tool')), 'effect': 'write' if d.get('effect') == 'write' else 'read',
                   'state': d.get('state') if d.get('state') in STATES else 'UNCERTAIN', 'argumentHash': d.get('argumentHash')}
                  for d in draft.get('dispatches', [])]
    # Candidate is diagnostic only: the exact private draft remains repairable
    # on the browser service. Never package an unverified write for replay.
    candidate = [{'source': s['source'], 'tool': _tool(s.get('tool'))}
                 for s in draft.get('candidate', {}).get('steps', [])]
    procedure = metadata.get('procedure') or {}
    if state == 'completed' and procedure.get('hash'):
        script = {'state': 'READY', 'executable': True, 'artifact': 'browser-procedure.json', 'hash': procedure['hash']}
    elif metadata.get('procedureState') == 'REPLAY_SUCCEEDED':
        script = {'state': 'REPLAYED', 'executable': False}
    elif metadata.get('verificationOnly'):
        script = {'state': 'VERIFICATION_ONLY', 'executable': False}
    elif draft.get('bundle') and draft.get('validation', {}).get('static') == 'passed':
        script = {'state': 'VALIDATED_DRAFT', 'executable': False}
    elif draft or history:
        script = {'state': 'DRAFT_RETAINED', 'executable': False}
    else:
        script = {'state': 'NO_RECORD', 'executable': False}
    script['workerState'] = metadata.get('procedureState', 'NOT_GENERATED')
    if draft:
        script['draftHash'] = digest(draft)
    attempt = metadata.get('businessAttempt') or {}
    submission = 'UNKNOWN' if metadata.get('manualOutcome') else attempt.get('submissionState', metadata.get('sourceSubmissionState', 'UNKNOWN'))
    delivery = {'format': FORMAT, 'taskId': task_id,
                'execution': {'state': state, 'submissionState': submission, 'failureCode': metadata.get('failureCode', ''),
                              'partialResults': bool(metadata.get('partialResults'))},
                'trace': {'historyHash': digest(history) if history else None, 'steps': observed_steps, 'dispatches': dispatches,
                          'humanTeachingSegments': len(history.get('humanTeaching', []))},
                'script': script, 'candidate': {'executable': False, 'steps': candidate},
                'recovery': {'automaticResubmit': False, 'requiresResultCheck': submission not in {'NOT_STARTED', 'NOT_DISPATCHED', 'VERIFIED', 'BUSINESS_VERIFIED'}}}
    persist(path, {'owner': actor, 'delivery': delivery})
    return delivery


def attach_delivery(task, root, actor):
    from a2a.types import Artifact, Part, FilePart, FileWithBytes
    delivery = build_delivery(root, task.id, actor, task.status.state.value, task.metadata or {})
    encoded = json.dumps(delivery, ensure_ascii=False, separators=(',', ':')).encode()
    task.metadata['componentDelivery'] = {'format': FORMAT, 'artifact': NAME, 'hash': 'sha256:' + hashlib.sha256(encoded).hexdigest(),
        'scriptState': delivery['script']['state'], 'recordedActions': len(delivery['trace']['steps']),
        'recordedDispatches': len(delivery['trace']['dispatches'])}
    task.artifacts = [a for a in (task.artifacts or []) if a.artifact_id != 'component-delivery']
    task.artifacts.append(Artifact(artifact_id='component-delivery', name=NAME, parts=[Part(root=FilePart(file=FileWithBytes(
        name=NAME, mimeType='application/json', bytes=base64.b64encode(encoded).decode()))) ]))

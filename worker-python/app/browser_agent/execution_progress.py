"""Business-facing progress derived from action receipts, never from model prose."""
import copy

TITLES = {'read': '读取资料', 'prepare': '整理与填写', 'review': '确认内容',
          'submit': '提交操作', 'verify': '核验结果'}


def actions_of(bundle):
    history = bundle.get('history', [])
    if isinstance(history, dict):
        history = history.get('history', [])
    return [action for item in history for action in (item.get('model_output') or {}).get('action', [])]


def action_phases(actions):
    phases, submitted = [], False
    for action in actions:
        name, args = next(iter(action.items()))
        if name in {'workflow_click', 'workflow_keys'} and args.get('effect') == 'write':
            phase, submitted = 'submit', True
        elif name == 'workflow_review' or name == 'request_human' and args.get('kind') == 'APPROVAL':
            phase = 'review'
        elif submitted:
            phase = 'verify'
        elif name in {'workflow_extract', 'workflow_collect', 'extract', 'workflow_time', 'get_current_time'}:
            phase = 'read'
        elif name in {'workflow_input', 'workflow_fill', 'workflow_render', 'workflow_transform', 'input', 'workflow_attach', 'workflow_verify_attachments'}:
            phase = 'prepare'
        else:
            phase = None
        phases.append(phase)
    # Navigation belongs to the next meaningful operation, without exposing URLs.
    following = 'read'
    for index in range(len(phases) - 1, -1, -1):
        following = phases[index] or following
        phases[index] = following
    return phases


class ExecutionProgress:
    def __init__(self, bundle):
        self.actions = actions_of(bundle)
        self.phases = action_phases(self.actions)
        self.receipts = ['PENDING'] * len(self.actions)
        self.cursor = 0

    def event(self, event):
        if self.cursor >= len(self.receipts):
            return
        self.receipts[self.cursor] = {'started': 'RUNNING', 'dispatching': 'DISPATCHING',
            'completed': 'SUCCEEDED', 'skipped': 'SKIPPED', 'failed': 'FAILED', 'uncertain': 'UNCERTAIN'}[event]
        if event in {'completed', 'skipped'}:
            self.cursor += 1

    def may_assist_preparation(self, *, bound_form=False):
        """A handoff is allowed only at an idle, unsubmitted preparation boundary.

        Form filling may be retained only when the live form contract will
        independently check those bound fields before the final submission.
        """
        if self.cursor>=len(self.actions) or self.receipts[self.cursor] not in {'PENDING','RUNNING','FAILED'}:return False
        for action,status in zip(self.actions[:self.cursor],self.receipts[:self.cursor]):
            if status=='SKIPPED':continue
            if status!='SUCCEEDED' or len(action)!=1:return False
            name,args=next(iter(action.items()))
            if name=='workflow_click' and args.get('effect')=='read':continue
            if name=='workflow_fill' and bound_form:continue
            if name not in {'navigate','workflow_navigate','workflow_query','workflow_tab','go_back','wait','scroll','find_text','find_elements','search_page','dropdown_options','workflow_stage','workflow_input','workflow_time','workflow_extract','workflow_collect','workflow_transform','workflow_calculate','workflow_render'}:return False
        # A supervised continuation must have a fresh review before the next write.
        remaining=self.actions[self.cursor:]
        reviewed=False
        for action in remaining:
            if 'workflow_review' in action:reviewed=True
            if any(name in {'workflow_click','workflow_keys'} and args.get('effect')=='write' for name,args in action.items()) and not reviewed:return False
        return True

    def may_replan_preparation(self):
        """Only a known pre-dispatch failure after an observation-only prefix.

        A failed or in-flight mutation, an earlier fill/upload/review, or an
        ambiguous action prevents a fresh plan. Skipped actions did not dispatch.
        """
        if self.cursor>=len(self.actions) or self.receipts[self.cursor]!='FAILED':return False
        for action,status in zip(self.actions[:self.cursor],self.receipts[:self.cursor]):
            if status=='SKIPPED':continue
            if status!='SUCCEEDED' or len(action)!=1:return False
            name,args=next(iter(action.items()))
            if name=='workflow_click':
                if args.get('effect')!='read':return False
            elif name not in {'navigate','workflow_navigate','workflow_query','workflow_tab','go_back','wait','scroll','find_text','find_elements','search_page','dropdown_options','workflow_stage','workflow_input','workflow_time','workflow_extract','workflow_collect','workflow_transform','workflow_calculate','workflow_render'}:
                return False
        return True

    def snapshot(self):
        rows = []
        for key, title in TITLES.items():
            receipts = [r for phase, r in zip(self.phases, self.receipts) if phase == key]
            if not receipts and key != 'verify':
                continue
            done = sum(r in {'SUCCEEDED', 'SKIPPED'} for r in receipts)
            state = ('SKIPPED' if receipts and all(r == 'SKIPPED' for r in receipts) else
                     'FAILED' if any(r in {'FAILED', 'UNCERTAIN'} for r in receipts) else
                     'SUCCEEDED' if receipts and done == len(receipts) else
                     'RUNNING' if any(r != 'PENDING' for r in receipts) else 'PENDING')
            # Final verification has its own receipt; opening a sent folder is not proof.
            if key == 'verify' and state == 'SUCCEEDED':
                state = 'RUNNING'
            rows.append({'id': key, 'title': title, 'status': state, 'completed': done, 'total': len(receipts)})
        writes = [r for action,r in zip(self.actions,self.receipts) if any(
            name in {'workflow_click','workflow_keys'} and args.get('effect')=='write' for name,args in action.items())]
        submission = ('UNCERTAIN' if any(r in {'DISPATCHING', 'UNCERTAIN'} for r in writes) else
                      'DISPATCHED' if 'SUCCEEDED' in writes else 'NOT_STARTED')
        return {'version': 1, 'phases': rows, 'currentPhase': self.phases[self.cursor] if self.cursor < len(self.phases) else 'verify',
                'completedActions': sum(r in {'SUCCEEDED', 'SKIPPED'} for r in self.receipts),
                'totalActions': len(self.actions), 'submissionState': submission, 'verificationState': 'PENDING'}


def present(snapshot, state, kind='INPUT'):
    value = copy.deepcopy(snapshot)
    value['state'] = state
    current = value.get('currentPhase', 'read')
    if state == 'input-required' and kind == 'APPROVAL':
        current = 'review'
    for phase in value['phases']:
        if state == 'working' and phase['status'] == 'WAITING_INPUT':
            phase['status'] = 'RUNNING'
        if phase['id'] == current and phase['status'] != 'SUCCEEDED':
            phase['status'] = {'input-required': 'WAITING_INPUT', 'canceled': 'CANCELED',
                               'failed': 'FAILED', 'rejected': 'FAILED'}.get(state, phase['status'])
        if phase['id'] == 'submit' and value['submissionState'] != 'NOT_STARTED':
            phase['detail'] = '已执行提交动作，结果仍需核验' if value['submissionState'] == 'DISPATCHED' else '提交结果不明确，需核验'
        if phase['id'] == 'verify' and state == 'completed':
            phase['status'] = 'SUCCEEDED'
            value['verificationState'] = 'VERIFIED'
    if state == 'completed':
        value['summary'] = '执行完成，结果已核验'
        for phase in value['phases']:
            if phase['id'] == 'submit':
                phase['detail'] = '提交结果已核验'
    elif value['submissionState'] != 'NOT_STARTED':
        value['summary'] = ('提交操作已执行，结果待核验' if value['submissionState'] == 'DISPATCHED' else '提交结果不明确，待核验')
        value['summary'] += {'canceled': '；执行已停止', 'failed': '；执行未完成', 'input-required': '；等待人工处理'}.get(state, '')
    else:
        value['summary'] = TITLES.get(current, '处理工作') + {'canceled': '时已停止', 'failed': '未完成',
            'input-required': '：等待你的处理', 'working': '中'}.get(state, '待开始')
    return value


def historical_progress(bundle, checkpoint, state):
    tracker = ExecutionProgress(bundle)
    count = checkpoint.get('completedActions')
    if not isinstance(count, int) or isinstance(count, bool) or not 0 <= count <= len(tracker.actions):
        return {}
    # Old checkpoints did not count skipped actions. Do not invent a prefix in that case.
    if any((a.get('workflow_click') or {}).get(k) for a in tracker.actions for k in ('when_visible', 'unless_visible')):
        return {}
    for _ in range(count):
        tracker.event('completed')
    if count < len(tracker.actions):
        tracker.event({'dispatching': 'dispatching', 'uncertain': 'uncertain', 'failed': 'failed'}.get(checkpoint.get('status'), 'started'))
    value = present(tracker.snapshot(), state)
    value['historical'] = True
    return value


def source_submission_state(history):
    """Classify exploration receipts without interpreting model prose or running a page."""
    safe = {'navigate', 'workflow_navigate', 'workflow_query', 'workflow_collect', 'workflow_tab', 'go_back', 'wait', 'scroll', 'switch', 'close',
            'find_text', 'find_elements', 'search_page', 'dropdown_options', 'screenshot', 'save_as_pdf',
            'workflow_input', 'workflow_time', 'workflow_extract', 'workflow_transform', 'workflow_calculate',
            'workflow_render', 'workflow_artifact', 'workflow_fill', 'workflow_review', 'done', 'extract', 'workflow_values', 'workflow_draft_status', 'workflow_draft_discard', 'workflow_outputs', 'workflow_stage', 'workflow_compare_prior_attachments'}
    if history.get('manualOutcome') == 'UNKNOWN' or any(segment.get('unsupported') for segment in history.get('humanTeaching', [])):
        return 'UNKNOWN'
    steps = history.get('history', [])
    if not steps:
        return 'UNKNOWN'
    seen = False
    for step in steps:
        planned = (step.get('model_output') or {}).get('action', [])
        results = step.get('result', [])
        if not planned:  # model-format failures, nothing dispatched
            continue
        if len(results) > len(planned):
            return 'UNKNOWN'
        # SDK batches can stop early. A missing read-only tail cannot have
        # submitted anything, but any absent write/unknown action blocks recovery.
        for action in planned[len(results):]:
            if not isinstance(action, dict) or len(action) != 1:
                return 'UNKNOWN'
            name, args = next(iter(action.items()))
            if name not in safe and not (name in {'workflow_click', 'workflow_keys'} and args.get('effect') == 'read'):
                return 'UNKNOWN'
        for action, receipt in zip(planned, results):
            meta = receipt.get('metadata') or {}
            observed = meta.get('executedAction')
            if not isinstance(observed, dict) or len(observed) != 1 or set(observed) != set(action):
                return 'UNKNOWN'
            name, args = next(iter(observed.items()))
            if not isinstance(args, dict) or any(action[name].get(k) != v for k, v in args.items()):
                return 'UNKNOWN'
            seen = True
            if meta.get('preflightRejected') is True:
                continue
            if name=='workflow_attach':
                return 'UNCERTAIN' if receipt.get('error') else 'DISPATCHED'
            if name in {'workflow_click', 'workflow_keys'}:
                if args.get('effect') == 'write':
                    return 'UNCERTAIN' if receipt.get('error') else 'DISPATCHED'
                if args.get('effect') != 'read':
                    return 'UNKNOWN'
            elif name not in safe:
                return 'UNKNOWN'
    return 'NOT_STARTED' if seen else 'UNKNOWN'

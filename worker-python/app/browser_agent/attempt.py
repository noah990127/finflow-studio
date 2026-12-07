"""Shared attempt contract for initial execution, replay and recovery.

A workflow definition describes intent; this object describes only the current
execution. Never persist this runtime context into the reusable definition.
"""
import hashlib
import json
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import re

def submission_state(checkpoint):
    """Translate final-submit evidence, not file selection, to recovery policy."""
    state = checkpoint.get('submissionState')
    return {'NOT_DISPATCHED':'NOT_STARTED', 'REJECTED':'NOT_STARTED', 'DISPATCHING':'UNKNOWN',
            'DISPATCHED':'DISPATCHED', 'BUSINESS_VERIFIED':'VERIFIED',
            'UNCERTAIN':'UNKNOWN', 'UNKNOWN':'UNKNOWN'}.get(state,'UNKNOWN')

def recovery_action(checkpoint):
    state = submission_state(checkpoint)
    if state == 'VERIFIED':
        return 'FINALIZE_ONLY'
    if state != 'NOT_STARTED':
        return 'VERIFY_ONLY'
    if any(f.get('state') == 'SELECTION_UNCERTAIN' for f in checkpoint.get('files', [])):
        return 'RECHECK_DRAFT'
    return 'CONTINUE_PREPARATION'

def compare_files(manifest, observed):
    """Conservative comparison of visible names, sizes and optional digests.
    Rounded sizes can disprove equality, but cannot prove content equality.
    """
    expected = {f.name:f for f in manifest}
    by_name = {f.get('name'):f for f in observed}
    if len(by_name) != len(observed) or set(expected) != set(by_name):
        return 'DIFFERENT'
    exact = True
    for name, obj in expected.items():
        other = by_name[name]
        digest = other.get('sha256')
        if digest:
            if digest.lower() != obj.sha256: return 'DIFFERENT'
        else:
            exact = False
        match = re.fullmatch(r'\s*(\d+(?:\.\d+)?)\s*(B|BYTES?|K(?:I?B)?|M(?:I?B)?)?\s*', str(other.get('size','')),re.I)
        if not match: continue
        raw,unit = match.groups()
        try: number=Decimal(raw)
        except InvalidOperation: continue
        unit = (unit or 'B').upper()
        if unit in ('B','BYTE','BYTES'):
            if number != obj.size: return 'DIFFERENT'
        else:
            powers = 1 if unit.startswith('K') else 2
            resolution = Decimal(10) ** -max(0,-number.as_tuple().exponent)
            # Accept either decimal or binary convention and floor/ceil/round.
            if not any(abs(Decimal(obj.size)/(base**powers)-number) <= resolution for base in (1000,1024)):
                return 'DIFFERENT'
    return 'EXACT_CONTENT' if exact else 'INDETERMINATE'

class AttemptContract:
    def __init__(self, goal, manifest, parameters=None, started_at=None):
        self.started_at=started_at or datetime.now(timezone.utc).isoformat()
        self.manifest=tuple(manifest)
        self.identity=hashlib.sha256(json.dumps({
            'goal':goal,'inputs':parameters or {},
            'files':[f.model_dump() for f in self.manifest],
            'startedAt':self.started_at},sort_keys=True,ensure_ascii=False).encode()).hexdigest()

    def context(self):
        files=[{'name':f.name,'bytes':f.size} for f in self.manifest]
        return ("\n本轮独立业务执行。本轮开始 UTC："+self.started_at+
                "。本轮绑定文件准确字节数："+json.dumps(files,ensure_ascii=False)+
                "。先检查历史记录时，只比较本轮要求的完整数据：同名、同主题、同收件人不代表相同业务结果。"
                "若历史附件名称或大小明显不同，则不是本轮相同附件，不能因为旧记录停止准备。观察历史附件后使用 workflow_compare_prior_attachments 判断差异（如该工具可用）。"
                "仅在有充分证据证明同一业务请求、相同附件内容和目标已满足时停止重复提交；存在真实歧义时先请求核对，不盲目提交。"
                "提交结果未知时只能核验，不得再提交。只有平台返回明确的输入校验拒绝时，允许修正字段后有限重试同一业务操作。不要把工序发布或重跑验证作为本轮业务完成条件。")

    def snapshot(self, checkpoint):
        return {'version':1,'attemptId':self.identity,'startedAt':self.started_at,
                'submissionState':submission_state(checkpoint),
                'nextAction':recovery_action(checkpoint)}

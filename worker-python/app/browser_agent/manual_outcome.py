"""Conservative outcome reconciliation after unrecordable human intervention.

A manual handoff is not a receipt of a submission or the contents of uploaded
files. This module only assesses current evidence; no page-mutating tools.
"""
import asyncio
import base64
from .interaction import BrowserTaskFailure


def needs_manual_review(receipt):
    return receipt is not None and receipt.get('unsupported', True)


async def reconcile_manual_outcome(checkpoint, progress, verifier, files, reason):
    checkpoint.mark_outcome_uncertain(reason)
    await progress({'manualOutcome': {'state':'VERIFYING','reason':reason}})
    if checkpoint.names:
        await progress({'attachmentCheckpoint':checkpoint.status()})

    async def inspect():
        try:
            async with asyncio.timeout(35):
                return True, await verifier()
        except BrowserTaskFailure as failure:
            return False, str(failure)
        except Exception:
            return False, '当前页面的独立核验暂未完成。'

    verified, evidence = await inspect()
    # Filename or a sent toast does not prove the pinned versions. After an
    # uncontrolled gesture even earlier draft receipts no longer prove content.
    if checkpoint.names or not verified:
        prompt = ('本轮附件版本及最终提交尚不能确认' if checkpoint.names else '本轮实际结果尚不能确认')
        handoff = await progress({'safeBoundary': True, 'recovery': prompt+'；可人工打开实际结果页面核对'})
        if handoff is not None and not verified:
            verified, evidence = await inspect()
    complete = verified and not checkpoint.names
    status = ('实际业务结果已独立核验，人工操作未录入固定脚本' if complete else
              '人工操作后需要核对实际结果；本轮附件版本未验证，不要重复提交' if checkpoint.names else
              '人工操作后结果仍未核实，不要重复提交')
    report = '# 人工操作结果核验\n\n'+status+'。\n\n## 当前页面核验\n\n'+str(evidence)[:2000]+'\n\n'
    if checkpoint.names:
        report += '平台没有可完整证明人工操作后附件版本的凭据。同名文件或发送提示不等于本轮文件内容已交付。\n'
    report += '\n本轮人工交还后未自动点击、上传或提交，也未将不明确的操作发布为固定工序。\n'
    retained=list(files)
    if len(retained)<10 and not any(f['name']=='manual-review.md' for f in retained):
        retained.append({'name':'manual-review.md','mimeType':'text/markdown','bytes':base64.b64encode(report.encode()).decode()})
    await progress({'manualOutcome':{'state':'VERIFIED' if complete else 'REVIEW_REQUIRED','reason':status}})
    return {'text':status+'。'+str(evidence)[:260], 'files':retained,
            'partial':not complete, 'failureCode':'MANUAL_RESULT_UNVERIFIED' if not complete else '',
            'procedureState':'NEEDS_REVIEW' if complete else 'NOT_GENERATED'}

"""Reviewed screenshot evidence, kept separate from immutable execution history.

Only trusted maintenance writes this sidecar; it is never accepted from a model
response or public request. Hashes bind each review to this owner's exact history
and the archived immediate post-action screenshot.
"""
import hashlib
import json
from .procedure import digest


def load_outcomes(root, task_id, actor, history):
    path = root / (task_id + '.outcomes.json')
    if not path.exists():
        return {}
    record = json.loads(path.read_text())
    if record.get('owner') != actor or record.get('historyHash') != digest(history):
        raise ValueError('提交结果证据与当前账号或原始记录不匹配')
    outcomes = {}
    for source, item in record.get('outcomes', {}).items():
        try:
            number, index = map(int, source.split(':'))
            steps = history['history']; step = steps[number - 1]
            actions = (step.get('model_output') or {})['action']
            name, args = next(iter(actions[index].items()))
            assert number > 0 and index >= 0 and number < len(steps)
            assert index == len(step['result']) - 1
            assert name in {'workflow_click', 'workflow_keys'} and args.get('effect') == 'write'
            assert item['state'] in {'rejected', 'succeeded'} and item.get('evidence')
            assert item.get('method') == 'reviewed_post_action_screenshot'
            assert item['screenshotSource'] == steps[number]['state']['screenshot_path']
            image = root / 'submission-evidence' / task_id / (source.replace(':', '-') + '.png')
            assert hashlib.sha256(image.read_bytes()).hexdigest() == item['screenshotHash']
        except (ValueError, KeyError, IndexError, AssertionError, FileNotFoundError, TypeError):
            raise ValueError('提交结果证据无效或截图已变化：' + source) from None
        outcomes[source] = {k: item[k] for k in ('state', 'evidence', 'method', 'screenshotHash')}
        outcomes[source]['verified'] = True
    return outcomes

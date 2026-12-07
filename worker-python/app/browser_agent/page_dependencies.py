"""Deterministic page preconditions for published and archived browser procedures."""
from urllib.parse import urlsplit
from .procedure import entry_url
from .interaction import BrowserTaskFailure

REVISION = 'page-sequence-v2'
PAGE_READS = {'workflow_extract', 'workflow_fill', 'workflow_click', 'workflow_keys', 'workflow_attach','workflow_verify_attachments',
              'scroll', 'find_text', 'find_elements', 'search_page', 'dropdown_options',
              'click', 'input', 'send_keys', 'select_dropdown', 'wait'}

class PageDependencyError(BrowserTaskFailure, ValueError):
    def __init__(self, step, expected, reason):
        self.step, self.expected = step, expected
        # Paths, not URL queries/session tokens, identify the failed precondition.
        location = urlsplit(expected)
        label = (location.hostname or '') + location.path
        super().__init__('PAGE_DEPENDENCY_INVALID', f'第 {step + 1} 步页面依赖不成立：{reason}（{label}）；流程未通过校验，不能发布或执行')


def validate_pages(history, initial_url):
    initial = entry_url(initial_url)
    tabs, active = [initial], 0
    for i, step in enumerate(history.get('history', [])):
        expected = entry_url((step.get('state') or {}).get('url', ''))
        actions = (step.get('model_output') or {}).get('action', [])
        for action in actions:
            tool, args = next(iter(action.items()))
            if tool in PAGE_READS:
                if urlsplit(expected).scheme not in {'https', 'http'}:
                    raise PageDependencyError(i, expected, '缺少来源页面')
                if tabs[active] != expected:
                    matches = [index for index, url in enumerate(tabs) if url == expected]
                    # Extraction already has this exact unique-tab switch at runtime.
                    if tool == 'workflow_extract' and len(matches) == 1:
                        active = matches[0]
                    else:
                        reason = '前序步骤未打开所需页面' if not matches else '缺少明确的标签页切换或存在重复页面'
                        raise PageDependencyError(i, expected, reason)
            context = step.get('pageContext') or {}
            after = entry_url(context.get('afterUrl', ''))
            if tool == 'navigate':
                target = entry_url(args.get('url', ''))
                if urlsplit(target).scheme not in {'http', 'https'}:
                    raise PageDependencyError(i, target, '导航目标无效')
                destination = after or target
                if args.get('new_tab', False):
                    tabs.append(destination); active = len(tabs) - 1
                else:
                    tabs[active] = destination
            elif tool == 'workflow_tab':
                target = entry_url(args.get('url', ''))
                matches = [index for index, url in enumerate(tabs) if url == target]
                if len(matches) != 1:
                    raise PageDependencyError(i, target, '切换目标必须是已打开的唯一页面')
                active = matches[0]
            elif tool in {'workflow_query', 'workflow_collect'}:
                # The query value changes; the observed public search endpoint remains stable.
                target = entry_url(args['base_url'])
                destination = after or target
                if args.get('new_tab', False):
                    tabs.append(destination); active = len(tabs) - 1
                else:
                    tabs[active] = destination
            elif tool in {'workflow_navigate', 'go_back'}:
                if not after:
                    raise PageDependencyError(i, expected, '导航缺少实际到达页面的凭据')
                tabs[active] = after
            elif tool in {'workflow_click', 'workflow_keys', 'click', 'send_keys', 'wait'} and after:
                # A captured post-action page is evidence; a later step's desired
                # page alone must never be used to invent a transition.
                if context.get('newTab'):
                    tabs.append(after); active = len(tabs) - 1
                else:
                    tabs[active] = after
    return {'revision': REVISION, 'status': 'passed'}

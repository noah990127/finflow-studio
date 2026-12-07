"""Compile observed, typed dataflow actions into native browser-use replay."""
import copy

from .dataflow import FLOW_ACTIONS, Values, check_action


def compile_flow(history, goal, *, authored=False):
    from .procedure import ENGINE, digest, entry_url, REPLAY_ACTIONS
    steps, bindings, parameters = [], [], {}
    contracts = Values()
    writes = set()
    user_inputs, consumed = set(), set()
    dependencies = {}
    def lineage(name):
        return {name} | set().union(*(lineage(parent) for parent in dependencies.get(name, set())))
    # Automatic compilation accepts dispatched evidence only. Explicitly authored
    # repairs use the same static checks, but never inherit execution success.
    for number, original in enumerate(history['history'], 1):
        planned = (original.get('model_output') or {}).get('action', [])
        results = [{} for _ in planned] if authored else original.get('result', [])
        if not planned:
            continue
        if len(results) > len(planned):
            raise ValueError('执行记录与动作数量不匹配')
        if len(results) != len(planned) and not all((r.get('metadata') or {}).get('executedAction') for r in results):
            raise ValueError('缺少实际动作凭据，不能把计划中的动作当作已执行')
        for index, record in enumerate(results):
            action = planned[index]
            observed = (record.get('metadata') or {}).get('executedAction')
            if observed:
                if set(observed) != set(action):
                    raise ValueError('实际动作顺序与计划不一致，需整理后发布')
                key = next(iter(observed))
                if any(action[key].get(field) != value for field, value in observed[key].items()):
                    raise ValueError('实际参数与计划不一致，需整理后发布')
                action = observed
            if len(action) != 1:
                raise ValueError('每个技术步骤必须是一个明确的工具调用')
            name, args = next(iter(action.items()))
            if record.get('error'):
                if (name in {'navigate', 'workflow_navigate', 'workflow_query', 'workflow_tab', 'search_page', 'find_text', 'find_elements', 'dropdown_options',
                             'workflow_input', 'workflow_time', 'workflow_extract', 'workflow_transform', 'workflow_render', 'workflow_artifact', 'workflow_collect', 'workflow_stage', 'workflow_verify_attachments'}
                        or (name in {'workflow_click', 'workflow_keys'} and args.get('effect') == 'read')
                        or (name in {'workflow_fill', 'workflow_attach', 'workflow_verify_attachments', 'workflow_click', 'workflow_keys', 'workflow_review', 'request_human'} and (record.get('metadata') or {}).get('preflightRejected') is True)):
                    continue
                raise ValueError(f'第 {number} 步 {name} 的操作结果不明，不能自动发布重放')
            if name in {'done', 'workflow_outputs', 'workflow_draft_status', 'workflow_draft_discard'}:
                continue
            if name == 'request_human':
                if args.get('kind') == 'LOGIN':
                    continue
                raise ValueError('人工输入或确认尚未绑定本轮数据；请使用固定确认步骤')
            if name not in FLOW_ACTIONS and name not in REPLAY_ACTIONS:
                raise ValueError('动作缺少固定执行适配器：' + name)
            if name in {'input', 'click', 'send_keys'}:
                raise ValueError('填写、点击或键盘操作缺少数据来源/副作用声明；请使用固定绑定工具')
            if name == 'navigate':
                from urllib.parse import urlsplit
                if urlsplit(args['url']).query:
                    raise ValueError('导航含会话参数，不能存入固定工序')
            if name in FLOW_ACTIONS:
                try:
                    check_action(contracts, name, args)
                except ValueError as error:
                    raise ValueError(f'第 {number} 步 {name} 数据契约校验失败：{error}') from None
                from .dataflow import document
                if name == 'workflow_input':
                    user_inputs.add(args['name'])
                if name in {'workflow_render', 'workflow_transform', 'workflow_calculate'}:
                    dependencies[args['name']] = {ref['source'] for ref in document(args['bindings_json']).values()}
                if name == 'workflow_collect':
                    dependencies[args['name']] = {document(args['binding_json'])['source']}
                    consumed.update(lineage(document(args['binding_json'])['source']))
                if name in {'workflow_fill','workflow_review','workflow_artifact','workflow_navigate','workflow_query'}:
                    consumed.update(lineage(document(args['binding_json'])['source']))
            if name in {'workflow_click', 'workflow_keys'} and args['effect'] == 'write':
                if args['operation'] in writes:
                    raise ValueError('对外操作标识重复，必须整理后发布')
                writes.add(args['operation'])
            if name=='workflow_attach':
                for alias in args['aliases']:
                    key='attachment:'+alias
                    if key in writes:raise ValueError('附件不得重复上传')
                    writes.add(key)
            state = copy.deepcopy(original['state'])
            elements = state.get('interacted_element') or []
            element = elements[index] if index < len(elements) else None
            if args.get('index') is not None and element is None:
                raise ValueError(f'第 {number} 步 {name} 缺少原生元素匹配信息（来源 {original.get("_source") or "未知"}），不能固化位置操作')
            if element and (element.get('attributes') or {}).get('type') == 'password':
                raise ValueError('登录凭证不能存入固定工序')
            state.update(url=entry_url(state.get('url', '')), tabs=[], screenshot_path=None, interacted_element=[element])
            action = copy.deepcopy(action)
            if name == 'workflow_input':
                key = args['name']
                parameters[key] = args['value']
                bindings.append({'parameter': key, 'step': len(steps), 'action': 0, 'tool': name, 'field': 'value'})
                action[name]['value'] = ''
            steps.append({'model_output': {'action': [action]}, 'state': state, 'result': [],
                          'metadata': None, 'pageContext': copy.deepcopy(original.get('pageContext', {}))})
    if not steps:
        raise ValueError('没有可发布的固定步骤')
    if user_inputs - consumed:
        raise ValueError('声明的用户输入未连接到实际操作或产物：' + ', '.join(sorted(user_inputs - consumed)))
    from .page_dependencies import validate_pages
    page_check = validate_pages({'history': steps}, goal.url)
    body = {'version': 2, 'engine': ENGINE, 'url': entry_url(goal.url), 'goal': goal.goal,
            'allowed_domains': goal.allowed_domains, 'approval_mode': goal.approval_mode,
            'history': {'history': steps}, 'bindings': bindings,
            'contracts': contracts.contracts,
            'toolVersions': tool_versions({'history': steps}),
            'validation': {'static': 'passed', 'firstExecution': 'not_tested' if authored else 'succeeded', 'replay': 'not_tested'},
            'pageValidation': page_check,
            'effects': {'writeOperations': sorted(writes), 'automaticRetry': False}}
    from .attachments import validate_attachment_actions
    aliases=[item.alias for item in getattr(goal,'attachment_manifest',[]) or []]
    validate_attachment_actions(body['history'],aliases)
    if aliases:body['attachmentAliases']=aliases
    planned_stages=getattr(goal,'business_stages',[]) or []
    if planned_stages:
        body['business_stages']=[s.model_dump() if hasattr(s,'model_dump') else s for s in planned_stages]
        expected=[s['id'] for s in body['business_stages']]
        actual=[a['workflow_stage']['stage_id'] for st in steps for a in st['model_output']['action'] if 'workflow_stage' in a]
        unique=[value for i,value in enumerate(actual) if i==0 or actual[i-1]!=value]
        if unique!=expected[:len(unique)] or any(x not in expected for x in actual):
            raise ValueError('业务工序标记与原计划顺序不一致')
    return {**body, 'hash': digest(body), 'parameters': parameters}


def author_procedure(steps, goal, source_hash):
    """Validate an explicitly repaired implementation; do not invent a replay receipt."""
    from .procedure import digest
    bundle = compile_flow({'history': steps}, goal, authored=True)
    bundle['provenance'] = {'method': 'explicit_repair', 'sourceHistoryHash': source_hash}
    bundle['hash'] = digest({k: v for k, v in bundle.items() if k not in {'hash', 'parameters'}})
    return bundle


def tool_versions(history):
    versions = {}
    for step in history['history']:
        for name, args in step['model_output']['action'][0].items():
            version = 2 if name == 'workflow_click' and (args.get('when_visible') or args.get('unless_visible')) else 1
            versions[name] = max(versions.get(name, 1), version)
    return versions


def candidate(history, reason):
    """A diagnostic artifact, never executable; omit page data and input values."""
    return {'version': 2, 'status': 'NEEDS_REVIEW', 'reason': reason,
            'steps': [{'step': i, 'tools': [next(iter(a), 'unknown') for a in (s.get('model_output') or {}).get('action', [])],
                       'planned': len((s.get('model_output') or {}).get('action', [])),
                       'returned': len(s.get('result', [])), 'hasError': any(r.get('error') for r in s.get('result', []))}
                      for i, s in enumerate(history.get('history', []), 1)]}

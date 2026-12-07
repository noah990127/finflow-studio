"""Repair page dependencies using successful receipts only. No browser or model calls."""
import copy
from types import SimpleNamespace
from .procedure import digest, entry_url, bind_procedure
from .page_dependencies import PageDependencyError, validate_pages
from .finalization import evidence, REVISION, closed_observation_routes, closed_readonly_tab_excursions
from .procedure_v2 import author_procedure


def restore_recorded_navigation(steps, records, initial_url):
    """Restore a unique successful navigation/redirect chain, without browser calls."""
    steps = copy.deepcopy(steps)
    added = []
    attempts = set()
    for _ in range(160):
        try:
            validate_pages({'history': steps}, initial_url)
            return steps, added
        except PageDependencyError as error:
            if '前序步骤未打开' not in str(error):
                raise
            chains = {}
            entries = list(records.items())
            retained = {step.get('_source') for step in steps}
            positions = {key:i for i,(key,_) in enumerate(entries)}
            # Only recover a read-only click from the same observed search/page
            # segment as the preceding retained page receipt. An identical base
            # URL alone does not prove that the dynamic search term matched.
            anchor = next((step.get('_source') for step in reversed(steps[:error.step])
                           if step.get('_source') in positions and next(iter(step['model_output']['action'][0])) in
                           {'navigate','workflow_navigate','workflow_query','workflow_collect','workflow_tab','workflow_extract','workflow_click','wait'}), None)
            for index, (key, record) in enumerate(entries):
                if record['failed']:
                    continue
                if record['tool'] == 'navigate':
                    # Query/session-bearing URLs cannot be restored into a reusable script.
                    from urllib.parse import urlsplit
                    if urlsplit(record['args'].get('url', '')).query:
                        continue
                elif record['tool'] == 'workflow_click' and record['args'].get('effect') == 'read':
                    if key in retained or anchor is None or positions[anchor] >= index or not record.get('pageContext', {}).get('afterUrl'):
                        continue
                    if entries[positions[anchor]][1]['state']['url'] != record['state']['url']:
                        continue
                    intervening = [r for _,r in entries[positions[anchor]+1:index] if not r['failed']]
                    if any(r['tool'] in {'navigate','workflow_navigate','workflow_query','workflow_collect','workflow_tab','go_back'}
                           or r.get('pageContext', {}).get('newTab')
                           or (r.get('pageContext', {}).get('afterUrl') and r['pageContext']['afterUrl'] != r['state']['url'])
                           or (r['tool'] in {'workflow_click','workflow_keys'} and r['args'].get('effect') != 'read')
                           for r in intervening):
                        continue
                else:
                    continue
                chain = [(key, record)]
                current = entry_url(record.get('pageContext', {}).get('afterUrl') or record['args'].get('url', ''))
                for next_key, following in entries[index + 1:]:
                    if current == error.expected:
                        break
                    if following['failed'] or following['tool'] != 'wait' or following['state']['url'] != current:
                        break
                    chain.append((next_key, following))
                    current = entry_url(following.get('pageContext', {}).get('afterUrl') or current)
                if current == error.expected:
                    identity = digest([(item['tool'], item['args'], item.get('pageContext', {})) for _, item in chain])
                    candidate = [{'_source': source, 'model_output': {'action': [{item['tool']: copy.deepcopy(item['args'])}]},
                                  'state': copy.deepcopy(item['state']), 'pageContext': copy.deepcopy(item.get('pageContext', {}))}
                                 for source,item in chain]
                    try:
                        validate_pages({'history': steps[:error.step]+candidate}, initial_url)
                    except PageDependencyError:
                        continue
                    chains[identity] = chain
            if len(chains) != 1:
                raise ValueError(str(error) + '；原记录中没有唯一、完整的导航凭据，不能自动补造') from None
            chain = next(iter(chains.values()))
            marker = (error.step, tuple(key for key, _ in chain))
            if marker in attempts or len(steps) + len(chain) > 160:
                raise ValueError('页面依赖无法根据现有凭据补齐，已停止重复整理')
            attempts.add(marker)
            restored = [{'_source': key, 'model_output': {'action': [{item['tool']: copy.deepcopy(item['args'])}]},
                         'state': copy.deepcopy(item['state']), 'pageContext': copy.deepcopy(item.get('pageContext', {}))}
                        for key, item in chain]
            steps[error.step:error.step] = restored
            added.extend(key for key, _ in chain)
    raise ValueError('页面依赖修复超过上限')


def repair_pages(bundle, history, outcomes=None):
    if bundle.get('hash') != digest({k: v for k, v in bundle.items() if k not in {'hash', 'parameters'}}):
        raise ValueError('原脚本校验值不匹配')
    provenance = bundle.get('provenance', {})
    if provenance.get('sourceHistoryHash') != digest(history):
        raise ValueError('原始成功记录与脚本不匹配，不能补造页面步骤')
    records, writes = evidence(history, outcomes)
    steps = copy.deepcopy(bundle['history']['history'])
    for binding in bundle['bindings']:
        steps[binding['step']]['model_output']['action'][binding['action']][binding.get('tool', 'input')][binding['field']] = bundle['parameters'][binding['parameter']]
    sources = iter(provenance.get('retainedActions', []))
    reviews = set(provenance.get('completedReviews', []))
    aligned = provenance.get('stepSources')
    if aligned is not None and len(aligned) != len(steps):
        raise ValueError('原脚本步骤来源数量不匹配')
    retained,removed=[],[]
    omitted=closed_observation_routes(history)|closed_readonly_tab_excursions(history)
    for index, step in enumerate(steps):
        name, args = next(iter(step['model_output']['action'][0].items()))
        generated = name == 'workflow_render' and args.get('name') in reviews
        source = aligned[index] if aligned is not None else ('' if generated else next(sources, None))
        if source is None:
            raise ValueError('原脚本步骤来源不完整，需重新整理草稿')
        if source:
            record = records.get(source)
            # Old archives may still contain an explicitly proven observation
            # round trip. Remove only the source IDs established by the immutable
            # evidence, never an arbitrary failed/missing action.
            if not record and source.split(':')[0].isdigit() and int(source.split(':')[0]) in omitted:
                if name not in {'workflow_click','workflow_tab','go_back','find_elements','find_text','search_page','wait','scroll'} or (name=='workflow_click' and args.get('effect')!='read'):
                    raise ValueError('旧脚本包含无法安全剔除的操作')
                removed.append(source);continue
            if not record or record['failed'] or record['tool'] != name and not (name == 'workflow_query' and record['tool'] == 'navigate'):
                raise ValueError('原脚本页面操作与成功凭据不匹配')
            if name == 'workflow_query' and record['tool'] == 'navigate':
                from .query_binding import public_query_target
                if (public_query_target(record['args']['url']) != (args.get('base_url'), args.get('query_key'))
                        or bool(record['args'].get('new_tab', False)) != bool(args.get('new_tab', False))):
                    raise ValueError('绑定搜索地址与原成功凭据不匹配')
            step['state']['url']=record['state']['url']
            if record.get('pageContext'):
                step['pageContext'] = copy.deepcopy(record['pageContext'])
        step['_source'] = source
        retained.append(step)
    if aligned is None and next(sources, None) is not None:
        raise ValueError('原脚本步骤来源数量不匹配')
    # The old archive discarded SPA route identity. Restore the initial route
    # only from its original first snapshot, on the exact same entry path.
    initial=bundle['url']
    if bundle.get('pageValidation',{}).get('revision')!='page-sequence-v2':
        first=entry_url((history['history'][0].get('state') or {}).get('url',''))
        if '#' not in initial and first.split('#',1)[0]==entry_url(initial):initial=first
    steps, added = restore_recorded_navigation(retained, records, initial)
    goal = SimpleNamespace(url=initial, goal=bundle['goal'], allowed_domains=bundle['allowed_domains'],
                           approval_mode=bundle.get('approval_mode', 'CONFIRM'),business_stages=bundle.get('business_stages',[]),
                           attachment_manifest=[SimpleNamespace(alias=alias) for alias in bundle.get('attachmentAliases',[])])
    repaired = author_procedure(steps, goal, digest(history))
    # Only provable observation loops are removed; all writes, inputs and
    # review content remain unchanged. Newly restored navigation is receipted.
    repaired['provenance'] = {**copy.deepcopy(provenance), 'method': 'page_dependency_repair',
        'repairedFromHash': bundle['hash'], 'restoredNavigationSources': added, 'removedObservationSources':removed, 'retainedActions':[step.get('_source', '') for step in steps], 'stepSources': [step.get('_source', '') for step in steps]}
    repaired['compilerRevision'] = REVISION
    repaired['validation']['sourceExecution'] = 'succeeded'
    if 'model' in bundle: repaired['model'] = copy.deepcopy(bundle['model'])
    repaired['hash'] = digest({k:v for k,v in repaired.items() if k not in {'hash','parameters'}})
    bind_procedure(repaired, repaired['parameters'])
    return repaired

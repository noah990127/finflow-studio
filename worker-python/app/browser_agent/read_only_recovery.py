"""Scope checks for recovery of an existing, explicitly read-only browser procedure."""
import re

READ_ACTIONS={'navigate','workflow_navigate','workflow_query','workflow_collect','workflow_tab','go_back','wait','scroll',
              'workflow_input','workflow_time','workflow_extract','workflow_transform','workflow_calculate','workflow_render',
              'workflow_artifact','workflow_stage','find_elements','find_text','search_page','dropdown_options'}
RECOVERABLE={'REPLAY_ELEMENT_NOT_FOUND','REPLAY_PAGE_MISMATCH','REPLAY_EXTRACTION_FAILED'}


def is_read_only_bundle(bundle):
    if not bundle or bundle.get('version')!=2 or bundle.get('effects',{}).get('writeOperations')!=[]:
        return False
    actions=[a for s in bundle.get('history',{}).get('history',[]) for a in s.get('model_output',{}).get('action',[])]
    if not actions:return False
    for action in actions:
        if len(action)!=1:return False
        name,args=next(iter(action.items()))
        if name=='workflow_click':
            if args.get('effect')!='read':return False
        elif name not in READ_ACTIONS:return False
    return True


def is_sent_folder_navigation(node):
    """An exact folder label is not the send operation.

    Never use the model-supplied operation name alone as navigation evidence.
    A submit control or a conflicting action attribute still blocks it.
    """
    if node is None:
        return False
    attrs=getattr(node,'attributes',{}) or {}
    if str(attrs.get('type','')).lower() in {'submit','password'}:
        return False
    ax=getattr(node,'ax_node',None)
    labels=[attrs.get('aria-label'),attrs.get('title'),getattr(ax,'name',None),getattr(node,'node_value',None)]
    # Mail folder titles may include an unread/count suffix.
    exact=re.compile(r'^(已发送|已发送邮件|已发邮件|发件箱|sent|sent items|sent mail)(?:\s*[(（]\d+[)）])?$',re.I)
    if not any(exact.fullmatch(str(label or '').strip()) for label in labels):
        return False
    conflicts=' '.join(str(attrs.get(k,'')) for k in ('href','id','name','data-action','formaction'))
    return not re.search(r'删除|提交|付款|支付|发送按钮|(?:^|[/_\-\s])(?:send|submit|delete|remove|pay|compose)(?:$|[/_?&\-\s])',conflicts,re.I)


def check_click(node,operation,effect):
    if effect!='read' or node is None:raise ValueError('只读恢复不允许提交或操作未知控件')
    attrs=getattr(node,'attributes',{}) or {}
    if attrs.get('type','').lower() in {'submit','password'}:raise ValueError('只读恢复不允许提交或填写凭证')
    labels=' '.join(str(attrs.get(k,'')) for k in ('aria-label','title','id','name','href','data-action'))
    ax=getattr(node,'ax_node',None)
    if ax is not None:labels+=' '+str(getattr(ax,'name','') or '')
    if str(getattr(node,'node_name','')).lower() in {'button','input'} or attrs.get('role')=='button':
        labels+=' '+str(getattr(node,'node_value','') or '')
    if is_sent_folder_navigation(node):
        # The exact folder label must not exempt other destructive actions.
        if re.search(r'删除|回复|转发|移动|付款|支付|提交|保存|delete|remove|reply|forward|move|submit|pay|save',labels+' '+operation,re.I):
            raise ValueError('只读恢复禁止可能改变外部业务状态的控件')
        return
    if re.search(r'删除|发送|回复|转发|移动|标记未读|清空|付款|支付|提交|保存|delete|remove|send|reply|forward|move|submit|pay|save',labels+' '+operation,re.I):
        raise ValueError('只读恢复禁止可能改变外部业务状态的控件')


def requires_current_selection(bundle):
    """A literal positioned click is not a stable definition of 'latest items'."""
    if not is_read_only_bundle(bundle):return False
    goal=bundle.get('goal','')
    if not re.search(r'最近|最新|当前|今日|今天|前[一二三四五六七八九十0-9]+|latest|recent|current|today|top\s*\d+',goal,re.I):return False
    actions=[a for s in bundle['history']['history'] for a in s['model_output']['action']]
    return any('workflow_click' in a for a in actions) and not any('workflow_collect' in a for a in actions)

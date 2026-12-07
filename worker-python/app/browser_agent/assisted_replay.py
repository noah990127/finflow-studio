"""Versioned candidate evidence for supervised, independently verified replay.

No keystroke capture, user input values, or automatic publication. A candidate
is not proof that the human's correction can be reproduced without assistance.
"""
import copy
import json
from pathlib import Path
from .procedure import bind_procedure, digest


def save_assistance(workspace, bundle, cursor, status, navigation=None):
    path=Path(workspace)/'assistance.json'
    value=json.loads(path.read_text()) if path.exists() else {'sourceHash':bundle['hash'],'events':[]}
    row={'actionOffset':cursor,'status':status}
    if navigation is not None:row['navigation']=navigation
    value['events'].append(row)
    from .finalization_jobs import persist
    persist(path,value)


def observed_control(matched,batch):
    """Only retain the actual successful dispatch receipt for the rematched target."""
    try:
        payload=matched.model_dump(exclude_none=True)
        name,args=next(iter(payload.items()))
        if name!='workflow_fill' and not (name=='workflow_click' and args.get('effect')=='read'):return None
        if len(batch)!=1 or batch[0].error:return None
        metadata=batch[0].metadata or {}
        actual=metadata.get('executedAction') or {}
        observed=actual.get(name) or {}
        if observed.get('index')!=args.get('index'):return None
        from .element_receipts import receipt_element
        element=receipt_element(metadata,name,observed)
        if element is None:return None
        attrs=element.get('attributes') or {}
        if attrs.get('type','').lower() in {'password','file'}:return None
        # No raw manual input values, accessible text, or arbitrary page attributes.
        import re
        element['attributes']={k:v for k,v in attrs.items() if k in {'id','name','type','role','class','tag'} and isinstance(v,str) and re.fullmatch(r'[-A-Za-z0-9_ ]{1,120}',v)}
        element['node_value']=''
        return {'index':observed['index'],'element':element}
    except (AttributeError,TypeError,ValueError,StopIteration):return None


def build_candidate(original, repairs):
    """Static-check a separate candidate; never claim unassisted validation."""
    if not repairs:return None
    bundle=copy.deepcopy(original)
    flat=[(step,i,action) for step in bundle['history']['history'] for i,action in enumerate(step['model_output']['action'])]
    for offset,receipt in repairs.items():
        if type(offset) is not int or not 0<=offset<len(flat):return None
        step,i,action=flat[offset];name,args=next(iter(action.items()))
        if name!='workflow_fill' and not (name=='workflow_click' and args.get('effect')=='read'):return None
        args['index']=receipt['index'];step['state']['interacted_element'][i]=copy.deepcopy(receipt['element'])
    bundle['validation']={**bundle.get('validation',{}),'replay':'not_tested','firstExecution':'not_tested','assistedExecution':'succeeded'}
    bundle['provenance']={**bundle.get('provenance',{}),'method':'assisted_replay_candidate','repairedFromHash':original['hash'],'assistedActionOffsets':sorted(repairs)}
    bundle['hash']=digest({k:v for k,v in bundle.items() if k not in {'hash','parameters'}})
    try:bind_procedure(bundle,bundle['parameters'])
    except (KeyError,TypeError,ValueError):return None
    return {'status':'NEEDS_REVIEW','reason':'人工协助后业务结果已核验；候选操作需独立重放验证，未替换原版本。','bundle':bundle}


def unique_semantic_control(original,payload,state):
    """Read/fill only: recover an unambiguous semantic target after handoff.

    Never use old positions, text substrings, arbitrary row selectors or a
    submit/file/password control. The resulting native action still goes
    through the ordinary current-page and field-contract checks.
    """
    if len(payload)!=1:return None
    name,args=next(iter(payload.items()))
    if name!='workflow_fill' and not (name=='workflow_click' and args.get('effect')=='read'):return None
    old=getattr(original,'attributes',{}) or {}
    tag=str(getattr(original,'node_name','')).lower()
    role=str(old.get('role','')).lower()
    if name=='workflow_click' and tag not in {'button','a'} and role not in {'button','link','tab'}:return None
    if name=='workflow_fill' and tag not in {'input','textarea'} and role!='textbox':return None
    if str(old.get('type','')).lower() in {'password','file','submit'}:return None
    keys=('aria-label','name','id') if name=='workflow_fill' else ('aria-label','title')
    labels={k:v for k in keys if isinstance((v:=old.get(k)),str) and 0<len(v)<=120}
    if not labels:return None
    candidates=[]
    for index,node in (getattr(getattr(state,'dom_state',None),'selector_map',{}) or {}).items():
        attrs=getattr(node,'attributes',{}) or {}
        if str(getattr(node,'node_name','')).lower()!=tag or (role and str(attrs.get('role','')).lower()!=role):continue
        if str(attrs.get('type','')).lower() in {'password','file','submit'} or old.get('type')!=attrs.get('type'):continue
        if any(attrs.get(k)==v for k,v in labels.items()):
            if name=='workflow_click':
                from .read_only_recovery import check_click
                try:check_click(node,args.get('operation',''), 'read')
                except ValueError:continue
            candidates.append(index)
    return candidates[0] if len(candidates)==1 else None

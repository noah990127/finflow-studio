"""Explicit versioned project attachments, scoped to one browser task.

Raw file bytes never enter the model, browser procedure or task history.
The only browser operation is setting a real file input from the manifest.
"""
import base64
import contextvars
import hashlib
import os
import re
from pathlib import Path
from urllib.parse import urlsplit
from pydantic import BaseModel, ConfigDict, Field, field_validator

MAX_FILE=5*1024*1024
MAX_TOTAL=12*1024*1024
ALIAS=re.compile(r'^[A-Za-z][A-Za-z0-9_-]{0,39}$')
active_payloads=contextvars.ContextVar("browser_project_attachment_payloads",default=None)


class AttachmentInfo(BaseModel):
    model_config=ConfigDict(extra="forbid")
    alias: str=Field(pattern=ALIAS.pattern)
    name: str=Field(min_length=1,max_length=180)
    size: int=Field(gt=0,le=MAX_FILE)
    sha256: str=Field(pattern=r"^[a-f0-9]{64}$")

    @field_validator("name")
    @classmethod
    def filename(cls,value):
        if value in {".",".."} or any(c in value for c in "/\\") or any(ord(c)<32 or ord(c)==127 for c in value):
            raise ValueError("附件必须使用正常文件名，不能包含路径")
        return value


def validate_manifest(manifest):
    if len(manifest)>10 or len({item.alias for item in manifest})!=len(manifest) or len({item.name for item in manifest})!=len(manifest) or sum(item.size for item in manifest)>MAX_TOTAL:
        raise ValueError("附件数量、文件名或大小超出限制")


def decode_payloads(manifest,payloads):
    validate_manifest(manifest)
    if payloads is None:payloads={}
    if not isinstance(payloads,dict) or set(payloads)!={item.alias for item in manifest}:
        raise ValueError("附件数据与已批准的文件清单不匹配")
    result={}
    for item in manifest:
        encoded=payloads[item.alias]
        if not isinstance(encoded,str) or len(encoded)>((item.size+2)//3)*4:
            raise ValueError("附件数据大小不匹配")
        try: data=base64.b64decode(encoded,validate=True)
        except (ValueError,TypeError) as exc: raise ValueError("附件数据格式无效") from exc
        if len(data)!=item.size or hashlib.sha256(data).hexdigest()!=item.sha256:
            raise ValueError("附件内容校验失败")
        result[item.alias]=data
    return result


def materialize(workspace,manifest,payloads):
    root=Path(workspace).resolve()/"project-attachments"
    if not manifest:
        return {}
    payloads=payloads or {}
    if set(payloads)!={item.alias for item in manifest}:
        raise ValueError("本轮附件缺失，未打开网站")
    root.mkdir(mode=0o700,exist_ok=False)
    result={}
    for item in manifest:
        data=payloads[item.alias]
        if hashlib.sha256(data).hexdigest()!=item.sha256 or len(data)!=item.size:
            raise ValueError("本轮附件内容校验失败")
        folder=root/item.alias
        folder.mkdir(mode=0o700)
        path=folder/item.name
        with path.open("xb") as f:f.write(data)
        path.chmod(0o600)
        result[item.alias]=(item,path)
    return result


def goal_dict(spec):
    """Preserve the serialized hash of historical requests with no attachments."""
    value=spec.model_dump()
    if not value.get("attachment_manifest"):value.pop("attachment_manifest",None)
    if not value.get("verification_only"):value.pop("verification_only",None)
    return value


def validate_replay_manifest(bundle,manifest):
    required=bundle.get("attachmentAliases",[])
    if not isinstance(required,list) or not all(isinstance(x,str) and ALIAS.fullmatch(x) for x in required):
        raise ValueError("固定附件绑定无效")
    if len(required)!=len(set(required)) or set(required)!={item.alias for item in manifest}:
        raise ValueError("固定工序缺少本轮准确附件，禁止使用历史文件")


async def upload_target(browser,index,allowed_hosts):
    """Resolve a specific observed control; never guess an unrelated file input."""
    state=await browser.get_browser_state_summary(include_screenshot=False)
    host=(urlsplit(state.url).hostname or "").lower()
    if host not in allowed_hosts:
        raise ValueError("当前附件页面不在授权网站范围内")
    node=state.dom_state.selector_map.get(index)
    if node is None:raise ValueError("指定附件控件已不存在")
    node=browser.find_file_input_near_element(node)
    if node is None or not browser.is_file_input(node):
        raise ValueError("指定控件附近没有可识别的真实文件输入框")
    # Use the SDK's focused session or the exact observed iframe target.
    session=await browser.get_or_create_cdp_session()
    frame_id=getattr(node,"frame_id",None)
    if frame_id:
        for target_id,target in browser.session_manager.get_all_targets().items():
            if target.target_type=="iframe" and str(target_id)==str(frame_id):
                session=await browser.get_or_create_cdp_session(target_id,focus=False)
                break
    tree=await session.cdp_client.send.Page.getFrameTree(session_id=session.session_id)
    def frames(value):
        yield value.get("frame",{})
        for child in value.get("childFrames",[]):yield from frames(child)
    frame_tree=tree.get("frameTree",{})
    root=frame_tree.get("frame",{})
    actual=next((f for f in frames(frame_tree) if str(f.get("id"))==str(frame_id)),None) if frame_id else root
    if not actual or (urlsplit(actual.get("url","")).hostname or "").lower() not in allowed_hosts:
        raise ValueError("附件控件所属页面无法核实或未获授权")
    from urllib.parse import urljoin
    parent=node
    while parent is not None:
        if str(getattr(parent,"node_name","")).lower()=="form":
            action=(getattr(parent,"attributes",{}) or {}).get("action")
            if action and (urlsplit(urljoin(actual.get("url",""),action)).hostname or "").lower() not in allowed_hosts:
                raise ValueError("附件表单提交目标未获授权")
            break
        parent=getattr(parent,"parent_node",None)
    return node,session,host


async def set_files(node,session,paths):
    if len(paths)>1 and "multiple" not in (getattr(node,"attributes",None) or {}):
        raise ValueError("该控件不支持一次选择多个文件，请逐个附件添加")
    await session.cdp_client.send.DOM.setFileInputFiles(
        params={"files":[str(p) for p in paths],"backendNodeId":node.backend_node_id},
        session_id=session.session_id)


def validate_attachment_actions(history,aliases):
    """Static replay boundary: only declared aliases, each once, verified before write."""
    if not isinstance(aliases,list) or len(aliases)!=len(set(aliases)) or any(not isinstance(a,str) or not ALIAS.fullmatch(a) for a in aliases):
        raise ValueError("固定附件清单无效")
    required=set(aliases)
    selected=set()
    verified=False
    for step in history.get("history",[]):
        for action in (step.get("model_output") or {}).get("action",[]):
            name,args=next(iter(action.items()))
            if name=="workflow_attach":
                values=args.get("aliases",[])
                if not values or len(values)!=len(set(values)) or not set(values)<=required or selected.intersection(values):
                    raise ValueError("固定附件动作缺少准确绑定或重复上传")
                selected.update(values)
                verified=False
            elif name=="workflow_verify_attachments":
                if not required or selected!=required:raise ValueError("附件核验必须发生在全部附件选择之后")
                verified=True
            elif name in {"workflow_click","workflow_keys"} and args.get("effect")=="write" and required and not verified:
                raise ValueError("固定对外提交前缺少本轮附件完整核验")
    if required and (selected!=required or not verified):
        raise ValueError("固定执行缺少完整附件选择及核验凭据")

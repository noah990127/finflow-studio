"""Source-first native Playwright recorder.

The archived source is immutable. The reusable source is a parameterized AST
projection of the original calls, not a serialized locator/action interpreter.
The safety boundary admits native selector-returning API members and user UI
actions with literal/parameter arguments; arbitrary Python/JS/network/OS access
is not executed. The actual Playwright API validates its own method semantics.
"""
import ast
import copy
import inspect
import hashlib
import json
import re
from playwright.async_api import Page, Locator, FrameLocator
from .context_evidence import evidence_for_source, valid_manifest, source_hash
from .program import canonical_url, origin, hash_program, SENSITIVE, locator_literal

# A capability boundary, not a separate implementation of these methods.
# Discover selectors/properties from the installed native API return types.
CLASSES={"Page":Page,"Locator":Locator,"FrameLocator":FrameLocator}
UI_ACTIONS=frozenset({"click","dblclick","hover","tap","fill","press","press_sequentially",
                      "clear","check","uncheck","set_checked","select_option","set_input_files",
                      "scroll_into_view_if_needed","focus","blur","drag_to"})
TEXT_ACTIONS={"fill","press_sequentially"}
PROTECTED_OPTIONS={"force","trial","no_wait_after"}
MAX_STEPS=200
ICON_LOCATOR=re.compile(r"page\.locator\('(?:path|rect|circle|ellipse|polygon|polyline|line)'\)(?:\.(?:nth\(\d+\)|first|last))?")

class SafetyError(ValueError):
    pass

def reject(node,reason):
    raise SafetyError(f"第 {getattr(node,'lineno','?')} 行：{reason}")

def member(cls,name,property_required=False):
    if name.startswith("_") or not name.isidentifier():return None
    try:obj=inspect.getattr_static(cls,name)
    except AttributeError:return None
    if isinstance(obj,property):
        if not property_required:return None
        obj=obj.fget
    elif property_required or not callable(obj):return None
    try:return inspect.signature(obj)
    except (ValueError,TypeError):return None

def return_selector(signature):
    result=CLASSES.get(str(signature.return_annotation).strip("'\"")) if signature else None
    return result if result in {Locator,FrameLocator} else None

def bind_signature(sig,node):
    if any(k.arg is None for k in node.keywords) or any(isinstance(a,ast.Starred) for a in node.args):
        reject(node,"不允许动态参数展开")
    try:return sig.bind(None,*node.args,**{k.arg:k.value for k in node.keywords})
    except TypeError:reject(node,"参数与当前 Playwright 原生接口不一致")

def constant_value(node):
    try:return ast.literal_eval(node)
    except (ValueError,TypeError,SyntaxError):reject(node,"需要录制的常量或业务输入")

def param_ref(name):
    return ast.Subscript(value=ast.Name(id="params",ctx=ast.Load()),slice=ast.Constant(name),ctx=ast.Load())

def ref_name(node):
    if isinstance(node,ast.Subscript) and isinstance(node.value,ast.Name) and node.value.id=="params" and isinstance(node.slice,ast.Constant) and isinstance(node.slice.value,str):
        return node.slice.value
    return None

def value(node,parameters,allow_selector=True):
    """Check AST data, not Python evaluation; native method handles its types."""
    if isinstance(node,ast.Constant):
        if type(node.value) not in {str,int,float,bool,type(None)}:reject(node,"非业务常量")
        if isinstance(node.value,str) and len(node.value)>100000:reject(node,"录制常量过长")
        return
    if isinstance(node,(ast.List,ast.Tuple)):
        for x in node.elts:value(x,parameters,allow_selector)
        return
    if isinstance(node,ast.Dict):
        for k,v in zip(node.keys,node.values):
            if not isinstance(k,ast.Constant) or not isinstance(k.value,str):reject(node,"只允许静态选项对象")
            value(v,parameters,allow_selector)
        return
    ref=ref_name(node)
    if ref is not None:
        if ref not in parameters:reject(node,"未知业务参数")
        return
    if isinstance(node,ast.BinOp) and isinstance(node.op,ast.Add):
        # Only generated string substitutions; no arbitrary arithmetic.
        for x in (node.left,node.right):
            if not (isinstance(x,ast.Constant) and isinstance(x.value,str) or ref_name(x) in parameters or isinstance(x,ast.BinOp)):
                reject(node,"不允许动态表达式")
            value(x,parameters,False)
        return
    if isinstance(node,ast.Call) and isinstance(node.func,ast.Attribute) and isinstance(node.func.value,ast.Name) and node.func.value.id=="re" and node.func.attr=="compile":
        # Existing regex validator only checks literals/flags; original syntax preserved.
        locator_literal(node)
        return
    if allow_selector and isinstance(node,(ast.Call,ast.Attribute)):
        if selector(node,parameters) in {Locator,FrameLocator}:return
    reject(node,"超出网页录制安全范围的表达式")

def selector(node,parameters):
    if isinstance(node,ast.Name) and node.id=="page":return Page
    if isinstance(node,ast.Attribute):
        owner=selector(node.value,parameters);sig=member(owner,node.attr,True)
        result=return_selector(sig)
        if result is not None:return result
        reject(node,"不允许访问非控件定位属性 "+node.attr)
    if isinstance(node,ast.Call) and isinstance(node.func,ast.Attribute):
        owner=selector(node.func.value,parameters)
        result=return_selector(member(owner,node.func.attr))
        if result is None:reject(node,"不允许调用非控件定位接口 "+node.func.attr)
        bind_signature(member(owner,node.func.attr),node)
        for item in [*node.args,*(k.value for k in node.keywords)]:value(item,parameters)
        # Credentials must remain part of manual login preparation, not the
        # reusable interaction. Avoid inspecting arbitrary page content.
        for item in ast.walk(node):
            if isinstance(item,ast.Constant) and isinstance(item.value,str) and SENSITIVE.search(item.value):
                reject(node,"登录凭据控件应在录制前准备")
        return result
    reject(node,"定位必须源于当前 Playwright 页面")

def key_allowed(key):
    if not isinstance(key,str) or not key or len(key)>60:return False
    parts=key.split("+")
    if len(parts)==1:
        # Playwright validates native key names. Browser/function shortcuts
        # and unrecorded clipboard reads are not reusable input.
        return bool(re.fullmatch(r"[A-Za-z0-9]|Tab|Enter|Escape|Arrow(?:Left|Right|Up|Down)|Backspace|Delete|Home|End|PageUp|PageDown|Space|Insert",key))
    mods=parts[:-1];base=parts[-1]
    if len(set(mods))!=len(mods) or not set(mods)<={"Control","ControlOrMeta","Meta","Shift"}:return False
    primary=set(mods)&{"Control","ControlOrMeta","Meta"}
    if len(primary)>1:return False
    if base in {"a","A","c","C","x","X"}:return bool(primary) and len(mods)==1
    if base in {"ArrowLeft","ArrowRight","ArrowUp","ArrowDown","Home","End","Backspace","Delete"}:return True
    return base=="Enter" and mods==["Shift"]

def action_call(node,parameters,start_scope):
    if not isinstance(node,ast.Call) or not isinstance(node.func,ast.Attribute):reject(node,"需要原生 Playwright 调用")
    action=node.func.attr;owner=selector(node.func.value,parameters)
    if action=="goto" and owner==Page:
        signature=member(Page,"goto");bound=bind_signature(signature,node)
        url=bound.arguments.get("url")
        if not isinstance(url,ast.Constant) or not isinstance(url.value,str) or origin(canonical_url(url.value))!=start_scope:
            reject(node,"导航超出明确授权站点或包含未经确认的动态地址")
        # Referer is an extra network capability; other native options allowed.
        if "referer" in bound.arguments:reject(node,"不允许自定义导航来源")
        for k in node.keywords:value(k.value,parameters,False)
        return action,bound
    if owner!=Locator or action not in UI_ACTIONS:
        reject(node,"不属于已授权的浏览器界面操作 "+action)
    sig=member(Locator,action)
    if sig is None:reject(node,"当前 Playwright 版本没有该界面方法 "+action)
    bound=bind_signature(sig,node)
    for k in node.keywords:
        if k.arg in PROTECTED_OPTIONS and not (isinstance(k.value,ast.Constant) and k.value.value is False):
            reject(node,"不允许关闭浏览器动作保护或使用试点击作为已执行")
    for item in [*node.args,*(k.value for k in node.keywords)]:value(item,parameters)
    if action=="press":
        key=bound.arguments.get("key")
        if not isinstance(key,ast.Constant) or not key_allowed(key.value):
            reject(node,"此按键可能依赖系统剪贴板、浏览器快捷键或外部提交；请人工处理")
    return action,bound

def original_calls(source):
    tree=ast.parse(source)
    runs=[n for n in tree.body if isinstance(n,(ast.FunctionDef,ast.AsyncFunctionDef)) and n.name=="run"]
    if len(runs)!=1:raise SafetyError("需要 Playwright Codegen 的 run 函数")
    result=[];closed=False
    for line in runs[0].body:
        if isinstance(line,ast.Assign):
            # Codegen bootstrapping belongs to our isolated browser runtime.
            # Do not execute it. Only recognize ordinary scaffold assignments.
            target=line.targets[0] if len(line.targets)==1 else None
            if not isinstance(target,ast.Name) or target.id not in {"browser","context","page"} or closed or result:
                reject(line,"不允许额外变量或自定义代码")
            v=line.value.value if isinstance(line.value,ast.Await) else line.value
            if isinstance(v,ast.Call) and isinstance(v.func,ast.Attribute) and v.func.attr in {"launch","new_context","new_page","launch_persistent_context"}:continue
            if isinstance(v,ast.Subscript) and isinstance(v.value,ast.Attribute) and v.value.attr=="pages":continue
            reject(line,"不允许自定义初始化代码")
        if not isinstance(line,ast.Expr):reject(line,"录制包含需独立授权的弹窗/下载或非网页操作代码")
        c=line.value.value if isinstance(line.value,ast.Await) else line.value
        if not isinstance(c,ast.Call) or not isinstance(c.func,ast.Attribute):reject(line,"不允许非 Playwright 调用")
        if c.func.attr=="close" and isinstance(c.func.value,ast.Name) and c.func.value.id in {"page","context","browser"} and not c.args and not c.keywords:
            closed=True;continue
        if closed:reject(line,"关闭网页后仍有操作")
        result.append((line.lineno,copy.deepcopy(c)))
    if not result or len(result)>MAX_STEPS:raise SafetyError("没有可验证的网页操作或动作超限")
    return result

def label_for(target,value):
    # Display hint only; not a custom locator representation.
    if isinstance(target,ast.Call) and isinstance(target.func,ast.Attribute):
        method=target.func.attr
        candidate=next((k.value for k in target.keywords if k.arg=="name"),None) if method=="get_by_role" else (target.args[0] if method in {"get_by_label","get_by_placeholder","get_by_test_id"} and target.args else None)
        if isinstance(candidate,ast.Constant) and isinstance(candidate.value,str) and candidate.value and len(candidate.value)<=80 and candidate.value!=value and not SENSITIVE.search(candidate.value):return candidate.value
    return None

def data_nodes(call,action,bound):
    # Only identify values that users should change across runs. Keep actual
    # Playwright options and selector expressions as source, including regex,
    # frame properties, nested filters and native position dicts.
    if action in TEXT_ACTIONS:return [("text",bound.arguments.get("value" if action=="fill" else "text"))]
    if action=="set_input_files":return [("file",bound.arguments.get("files"))]
    if action=="select_option":
        return [("text",bound.arguments[k]) for k in ("value","label") if k in bound.arguments and not (isinstance(bound.arguments[k],ast.Constant) and bound.arguments[k].value is None)]
    return []

def replace_node(root,old,new):
    class Replace(ast.NodeTransformer):
        def visit(self,node):
            return copy.deepcopy(new) if node is old else super().visit(node)
    return Replace().visit(root)

def arg_metadata(node):
    ref=ref_name(node)
    if ref is not None:return {"param":ref}
    if isinstance(node,(ast.List,ast.Tuple)):return [arg_metadata(x) for x in node.elts]
    if isinstance(node,ast.Constant):return node.value
    return None

def metadata(call,action,bound,sid,line,proof=None):
    result={"id":sid,"action":action,"sourceLine":line,
            "targetSource":ast.unparse(call.func.value),"args":[]}
    if action=="goto":result["args"]=[arg_metadata(bound.arguments["url"])]
    elif action=="press":result["args"]=[arg_metadata(bound.arguments["key"])]
    elif action in TEXT_ACTIONS:result["args"]=[arg_metadata(bound.arguments["value" if action=="fill" else "text"])]
    elif action=="set_input_files":result["args"]=[arg_metadata(bound.arguments["files"])]
    if proof and proof.get("action")==action:result["contextEvidence"]=proof
    return result

def selector_texts(target):
    for node in ast.walk(target):
        if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Attribute):
            continue
        refs = [k.value for k in node.keywords if k.arg in {"has_text", "text"}]
        if node.func.attr == "get_by_text":
            refs.extend(node.args[:1])
        if node.func.attr == "locator" and node.args and isinstance(node.args[0], ast.Constant):
            literal = node.args[0].value
            if isinstance(literal, str) and literal.startswith("text="):
                yield literal[5:].strip('"').strip("'")
        for ref in refs:
            if isinstance(ref, ast.Constant) and isinstance(ref.value, str):
                yield ref.value


def guided_projection(compiled, manifest, proofs, manual, bindings):
    """Preserve native calls except a proven refocus in the just-filled editor."""
    events = {a["line"]: a for a in manifest.get("actions", [])
              if a.get("line") in proofs and a.get("action") == "click"}
    fields = manifest.get("fields", {})
    editors = manifest.get("editors", {})
    dynamic = {name: " ".join(text.split()) for text, name in bindings.items()}
    seen = set()
    kept = []
    submit = None
    for index, (line, call) in enumerate(compiled):
        event = events.get(line, {})
        target = call.func.value
        action = call.func.attr
        previous_line, previous = kept[-1] if kept else (None, None)
        following = compiled[index+1][1].func.attr if index+1 < len(compiled) else None
        editor = event.get("editor")
        plain_focus = (
            editor and editor == editors.get(str(previous_line))
            and fields.get(str(previous_line)) and previous is not None
            and previous.func.attr == "fill" and previous.args
            and action == "click" and not call.args and not call.keywords
            and line not in manual and previous_line not in manual
            and following not in {"press","press_sequentially","drag_to","dblclick"}
            and isinstance(target, ast.Call) and target.func.attr == "get_by_text"
            and isinstance(target.func.value, ast.Name) and target.func.value.id == "page"
        )
        redundant = False
        for text in selector_texts(target):
            needle = " ".join(text.split())
            matches = {name for name, value in dynamic.items() if needle and needle in value}
            if not matches:
                continue
            if plain_focus and ref_name(previous.args[-1]) in matches:
                redundant = True
                break
            # Full later references are parameterized below. Never bind a
            # fragment to the whole document or use it before its producer.
            if text in bindings and bindings[text] in seen:
                continue
            if editor or len(needle) >= 8 or text in bindings:
                reject(call,"点击依赖尚未填入或会变化的内容。请在输入框外选择固定控件，已提交请勿重发。")
        if redundant:
            continue
        if event.get("submit") in ("form","submit","send") and action == "click":
            if submit is not None:
                reject(call,"发现多个可能的提交操作，无法安全重复办理。请核对本次结果，勿重复提交。")
            submit = (line, event["submit"], event.get("submitLabelHash"))
        kept.append((line, call))
        if action in TEXT_ACTIONS:
            seen.update(ref_name(arg) for arg in [*call.args, *(k.value for k in call.keywords)])
    return kept, submit


def import_native(source,start_url,title,context_manifest=None,business_start_line=None,field_hashes=None):
    if len(source)>200000:raise SafetyError("录制文件过大")
    entry=canonical_url(start_url);scope=origin(entry)
    if valid_manifest(source,context_manifest) and "pending-fill" in context_manifest.get("gaps", []):
        raise SafetyError("填写仍在核验，本次示范未完整保存。请先核对网页结果，勿重复提交。")
    if valid_manifest(source,context_manifest) and any(str(g).startswith("download-") for g in context_manifest.get("gaps", [])):
        raise SafetyError("下载尚未完成或无法关联到唯一操作。已收到的文件可在项目资料中查看；请示范一次明确的下载操作。")
    if valid_manifest(source,context_manifest) and context_manifest.get("gaps"):
        raise SafetyError("原始录制包含需独立授权的弹窗、下载或其他事件；脚本已保存")
    calls=original_calls(source)
    if business_start_line is not None:
        points=[i for i,(line,c) in enumerate(calls) if line==business_start_line and c.func.attr=="goto"]
        if len(points)!=1 or points[0]==0:raise SafetyError("业务入口必须选择已有录制中的后续导航")
        calls=calls[points[0]:]
        _,bound=action_call(calls[0][1],set(),scope)
        entry=canonical_url(bound.arguments["url"].value)
    if calls[0][1].func.attr!="goto":
        calls.insert(0,(0,ast.parse(f"page.goto({entry!r})",mode="eval").body))
    proofs=evidence_for_source(source,context_manifest)
    manifest=context_manifest if valid_manifest(source,context_manifest) else {}
    manual=set(manifest.get("manualAfter",[]))
    params=[];bindings={};compiled=[]
    def parameter(kind,old,target):
        name=f"{'file' if kind=='file' else 'field'}_{len(params)+1:03}"
        default=("附件 " if kind=="file" else "填写项 ")+str(1+sum(p["kind"]==kind for p in params))
        label=label_for(target,old) if kind=="text" else None
        params.append({"name":name,"kind":kind,"label":label or default})
        if kind=="text" and isinstance(old,str) and old:
            bindings[old]=name
            digest=hashlib.sha256(old.replace("\r\n","\n").strip().encode()).hexdigest()
            matches=[key for key,value in (field_hashes or {}).items() if value==digest]
            recorded=manifest.get("fields",{}).get(str(line))
            if recorded in matches:matches=[recorded]
            if len(matches)==1:
                params[-1].update(workflowField=matches[0],label={"body":"正文","recipient":"收件人","subject":"主题"}[matches[0]])
        return param_ref(name)
    uploads={e["line"]:e["files"] for e in (context_manifest or {}).get("actions",[])
             if e.get("action")=="set_input_files" and e.get("files")} if valid_manifest(source,context_manifest) else {}
    for line,call in calls:
        action,bound=action_call(call,set(),scope)
        if line in uploads and action=="fill":
            names=uploads[line]
            if constant_value(bound.arguments["value"])!="C:\\fakepath\\"+names[0]:
                reject(call,"附件选择与录制值不一致")
            call.func.attr="set_input_files"
            call.args=[ast.List(elts=[ast.Constant(n) for n in names],ctx=ast.Load())]
            call.keywords=[]
            action,bound=action_call(call,set(),scope)
        elif action=="fill" and str(constant_value(bound.arguments["value"])).startswith("C:\\fakepath\\"):
            reject(call,"附件缺少选择记录")
        target=call.func.value
        for kind,node in data_nodes(call,action,bound):
            if node is None:reject(call,"未记录输入值")
            old=constant_value(node)
            if isinstance(old,(list,tuple)):
                if not old and kind=="file":continue # native file input clear
                if not all(isinstance(x,str) for x in old):reject(node,"输入需要文本或文件路径")
                replacement=ast.List(elts=[parameter(kind,x,target) for x in old],ctx=ast.Load())
            elif isinstance(old,str):replacement=parameter(kind,old,target)
            else:reject(node,"输入需为已录制文本或文件")
            call=replace_node(call,node,replacement)
        compiled.append((line,call))
    # Rewrite only literal data references in selectors. No round-trip through
    # a locator protocol, no rebuilding of native method chains.
    class Substitute(ast.NodeTransformer):
        def visit_Constant(self,node):
            v=node.value
            if isinstance(v,str) and v in bindings:return ast.copy_location(param_ref(bindings[v]),node)
            if isinstance(v,str) and any(len(k)>=5 and k in v for k in bindings):
                # Build literal concatenations around exact recorded values.
                # No executable string evaluation or inferred selectors.
                keys=sorted((k for k in bindings if len(k)>=5),key=len,reverse=True)
                chunks=re.split("("+ "|".join(re.escape(k) for k in keys)+")",v)
                nodes=[param_ref(bindings[x]) if i%2 else ast.Constant(x) for i,x in enumerate(chunks)]
                expr=nodes[0]
                for piece in nodes[1:]:expr=ast.BinOp(left=expr,op=ast.Add(),right=piece)
                return ast.copy_location(expr,node)
            return node
        def visit_Call(self,node):
            if isinstance(node.func,ast.Attribute) and isinstance(node.func.value,ast.Name) and node.func.value.id=="re":
                # Do not inject literal values into regex syntax. A dynamic
                # regex containing old business input needs an explicit parameter.
                if any(isinstance(x,ast.Constant) and isinstance(x.value,str) and any(len(k)>=5 and k in x.value for k in bindings) for x in node.args):
                    reject(node,"正则含业务输入，需明确该参数，而非保留原值")
                return node
            return self.generic_visit(node)
    submit = None
    if manifest.get("guided"):
        compiled, submit = guided_projection(compiled, manifest, proofs, manual, bindings)
    steps=[];body=[]
    for i,(line,call) in enumerate(compiled,1):
        if call.func.attr!="goto":call.func.value=Substitute().visit(call.func.value)
        else:
            if any(isinstance(x,ast.Constant) and isinstance(x.value,str) and any(len(k)>=5 and k in x.value for k in bindings) for x in call.args):
                reject(call,"导航含录制输入，请使用业务页面地址")
        ast.fix_missing_locations(call)
        action,bound=action_call(call,{p["name"] for p in params},scope)
        steps.append(metadata(call,action,bound,str(i),line,proofs.get(line)))
        # Only a bare, page-wide geometry locator needs a painted point.
        # Keep semantic button locators and explicit click options untouched.
        proof=proofs.get(line)
        if (action=="click" and proof and proof.get("icon") and not call.args and not call.keywords
                and ICON_LOCATOR.fullmatch(steps[-1]["targetSource"])):
            steps[-1]["iconPoint"]=proof["icon"]
        download=manifest.get("downloads",{}).get(str(line))
        if download:steps[-1]["download"]=download
        if line in manual:steps[-1]["manualAfter"]=True
        body.append("    "+ast.unparse(call))
    native_body="def recorded(page, params):\n"+"\n".join(body)+"\n"
    result={"version":3,"title":title.strip()[:120],"entry":entry,"steps":steps,
            "parameters":params,"submitStep":None,"originalSourceHash":source_hash(source),"nativeBody":native_body}
    if submit:
        submitted = next(step for step in steps if step["sourceLine"] == submit[0])
        submitted["submitKind"] = submit[1]
        if submit[2]:
            submitted["submitLabelHash"] = submit[2]
        result["submitStep"] = submitted["id"]
    if business_start_line is not None:result["businessStartLine"]=business_start_line
    result["nativeSource"]=hooked_source(result)
    result["hash"]=hash_program(result)
    return result

def hooked_source(program, *, prepared_count=0):
    """Revalidate the persisted native body and wrap its original calls directly."""
    tree=ast.parse(program["nativeBody"])
    if len(tree.body)!=1 or not isinstance(tree.body[0],ast.FunctionDef) or tree.body[0].name!="recorded":
        raise SafetyError("原生脚本结构不合法")
    fun=tree.body[0]
    if [a.arg for a in fun.args.args]!=["page","params"] or fun.decorator_list or fun.args.defaults or fun.args.kwonlyargs or fun.args.vararg or fun.args.kwarg or fun.args.posonlyargs:
        raise SafetyError("原生脚本入口不合法")
    if not len(fun.body)==len(program["steps"])<=MAX_STEPS:raise SafetyError("原生脚本与操作记录不一致")
    scope=origin(program["entry"]);names={p["name"] for p in program["parameters"]}
    lines=["async def procedure(page, params, run):"]
    for index,(line,s) in enumerate(zip(fun.body,program["steps"])):
        if not isinstance(line,ast.Expr):reject(line,"原生脚本不允许自定义控制流")
        call=line.value;action,bound=action_call(call,names,scope)
        echoed=metadata(call,action,bound,s["id"],s["sourceLine"])
        if action!=s["action"] or echoed["args"]!=s["args"] or echoed["targetSource"]!=s["targetSource"]:
            raise SafetyError("原生脚本与操作记录不一致")
        # Required input values come from explicit runtime parameters.
        for kind,node in data_nodes(call,action,bound):
            refs=[node] if not isinstance(node,(ast.List,ast.Tuple)) else node.elts
            expected={p["name"] for p in program["parameters"] if p["kind"]==kind}
            if any(ref_name(n) not in expected for n in refs):reject(call,"输入值未绑定到本轮授权参数")
        lines.append("    async with run.step("+repr(s["id"])+") as step:")
        if index < prepared_count:
            if action!="goto" or s.get("manualAfter"):
                raise SafetyError("只能复用登录准备期间已完成的入口导航")
            lines.append("        await step.prepared_navigation()")
        elif action=="goto":
            lines.append("        await step.before_navigation("+ast.unparse(bound.arguments["url"])+")")
            lines.append("        await "+ast.unparse(call))
        else:
            lines.append("        target = await step.target("+ast.unparse(call.func.value)+")")
            lines.append("        await step.before_action()")
            direct=copy.deepcopy(call);direct.func.value=ast.Name(id="target",ctx=ast.Load())
            download=s.get("download")
            if download:
                if not isinstance(download,dict) or not isinstance(download.get("name"),str) or not 0<len(download["name"])<=180 or action not in {"click","press","dblclick"}:
                    reject(call,"下载必须绑定到原始触发动作")
                right=constant_value(bound.arguments["button"])=="right" if "button" in bound.arguments else False
                if download.get("mode")=="image" and right and action=="click":
                    lines.append("        await step.save_target_image()")
                elif download.get("mode")=="event" and not right:
                    lines.append("        async with page.expect_download(timeout=30000) as download_info:")
                    lines.append("            await "+ast.unparse(direct))
                    lines.append("        await step.save_download(await download_info.value)")
                else:reject(call,"下载类型与录制动作不匹配")
            elif s.get("iconPoint"):
                point=s["iconPoint"]
                if (action!="click" or call.args or call.keywords
                        or not ICON_LOCATOR.fullmatch(echoed["targetSource"])
                        or not isinstance(point,dict)
                        or point!=s.get("contextEvidence",{}).get("icon")
                        or not isinstance(point.get("digest"),str)
                        or not re.fullmatch("[0-9a-f]{64}", point["digest"])
                        or type(point.get("part")) is not int or not 0<=point["part"]<128
                        or not all(type(point.get(k)) in (int,float) and 0<point[k]<1 for k in ("x","y"))):
                    reject(call,"图标点击与原生操作不一致")
                lines.append("        await target.click(position=step.position)")
            else:
                lines.append("        await "+ast.unparse(direct))
            lines.append("        await step.returned()")
    return "\n".join(lines)+"\n"

"""Import Playwright Codegen output without executing arbitrary Python.

The raw Codegen file is archived privately before conversion. All recorded field contents
become required run parameters; no captured text values or local file paths
are saved with the reusable component. Unknown syntax is a visible adaptation gap.
"""
import ast
import hashlib
import json
import re
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit, parse_qsl
from .context_evidence import evidence_for_source,valid_manifest

SENSITIVE=re.compile(r"password|passwd|passcode|one.time|otp|credential|secret|验证码|密码",re.I)
LOCATORS={"locator","get_by_role","get_by_label","get_by_text","get_by_placeholder","get_by_test_id","get_by_alt_text","get_by_title","nth","filter"}
ACTIONS={"click","fill","press","select_option","check","uncheck","set_input_files","goto","dblclick"}
KEYS={"Tab","Enter","Escape","ArrowDown","ArrowUp","ArrowLeft","ArrowRight","Backspace","Delete","Home","End"}
EDIT_MODIFIERS={"Control","Meta","ControlOrMeta","Shift"}
EDIT_NAVIGATION={"ArrowLeft","ArrowRight","ArrowUp","ArrowDown","Home","End"}
def editing_shortcut(key):
    if not isinstance(key,str):return False
    parts=key.split("+")
    if len(parts)<2 or len(parts)>3:return False
    mods=parts[:-1];base=parts[-1]
    if len(set(mods))!=len(mods) or not set(mods)<=EDIT_MODIFIERS:return False
    primary=set(mods)&{"Control","Meta","ControlOrMeta"}
    if len(primary)>1:return False
    # Explicit text editing intent, not arbitrary browser/menu shortcuts.
    if base in {"a","A"}:return bool(primary) and len(mods)==1
    if base in EDIT_NAVIGATION:return True
    return base in {"Backspace","Delete"} and bool(primary)

def supported_key(key):
    return isinstance(key,str) and (key in KEYS or editing_shortcut(key))


def origin(url):
    p=urlsplit(url)
    if p.scheme not in {"http","https"} or not p.hostname or p.username or p.password:
        raise ValueError("仅允许不含凭据的 HTTP(S) 地址")
    return (p.scheme,p.hostname,p.port or (443 if p.scheme=="https" else 80))


def canonical_url(url):
    p=urlsplit(url);origin(url)
    # Business route parameters are part of the user's demonstrated URL.
    # Preserve order, encoding, repeats and hash-router query parameters.
    # Explicit authentication secrets must still not be persisted in scripts.
    credential_keys={"password","passwd","passcode","access_token","refresh_token","id_token",
                     "session_token","sessionid","session_id","authorization","api_key","apikey","client_secret"}
    for query in (p.query,p.fragment.partition("?")[2] if "?" in p.fragment else p.fragment):
        for name,_ in parse_qsl(query,keep_blank_values=True):
            if name.lower().replace("-","_") in credential_keys:
                raise ValueError("网址含登录凭据参数；请先登录，再使用业务页面地址")
    return urlunsplit((p.scheme,p.netloc,p.path or "/",p.query,p.fragment))


def literal(node):
    try:v=ast.literal_eval(node)
    except (ValueError,TypeError,SyntaxError):raise ValueError("录制包含动态代码；请改为标准 Codegen 操作") from None
    if not isinstance(v,(str,bool,int,list,type(None))) or isinstance(v,list) and not all(isinstance(x,str) for x in v):
        raise ValueError("录制参数类型暂不支持")
    return v


def locator_literal(node):
    # Codegen uses literal re.compile(...) in locators such as filter(has_text=...).
    # Recognize that exact AST shape, never execute recorded source or arbitrary calls.
    if isinstance(node,ast.Call) and isinstance(node.func,ast.Attribute) and isinstance(node.func.value,ast.Name) and node.func.value.id=="re" and node.func.attr=="compile":
        if not 1<=len(node.args)<=2 or len(node.keywords)>1 or (len(node.args)==2 and node.keywords):
            raise ValueError("正则定位参数暂不支持")
        pattern=literal(node.args[0])
        if not isinstance(pattern,str) or len(pattern)>1000:raise ValueError("正则定位表达式不合法或过长")
        def flag(n):
            allowed={"I":re.I,"IGNORECASE":re.I,"M":re.M,"MULTILINE":re.M,"S":re.S,"DOTALL":re.S}
            if isinstance(n,ast.Attribute) and isinstance(n.value,ast.Name) and n.value.id=="re" and n.attr in allowed:
                return int(allowed[n.attr])
            if isinstance(n,ast.BinOp) and isinstance(n.op,ast.BitOr):return flag(n.left)|flag(n.right)
            if isinstance(n,ast.Constant) and type(n.value) is int and n.value>=0 and not n.value & ~int(re.I|re.M|re.S):return n.value
            raise ValueError("正则定位包含不支持的标志")
        flags=0
        if len(node.args)==2:flags=flag(node.args[1])
        if node.keywords:
            if node.keywords[0].arg!="flags":raise ValueError("正则定位参数暂不支持")
            flags=flag(node.keywords[0].value)
        try:re.compile(pattern,flags)
        except re.error:raise ValueError("正则定位表达式无效") from None
        return {"regex":pattern,"flags":flags}
    return literal(node)

def call_args(node,*,locator=False):
    read=locator_literal if locator else literal
    args=[read(v) for v in node.args]
    kwargs={k.arg:read(k.value) for k in node.keywords if k.arg}
    if len(kwargs)!=len(node.keywords):raise ValueError("不支持动态关键字参数")
    return args,kwargs


def locator_chain(node):
    if isinstance(node,ast.Name) and node.id=="page":return []
    if isinstance(node,ast.Attribute) and node.attr in {"first","last"}:
        return [*locator_chain(node.value),{"method":node.attr,"args":[],"kwargs":{}}]
    if not isinstance(node,ast.Call) or not isinstance(node.func,ast.Attribute) or node.func.attr not in LOCATORS:
        method = (node.func.attr if isinstance(node,ast.Call) and isinstance(node.func,ast.Attribute)
                  else node.attr if isinstance(node,ast.Attribute) else type(node).__name__)
        raise ValueError(f"第 {getattr(node,'lineno','?')} 行：暂未适配定位方式 {method}")
    method=node.func.attr
    args,kwargs=call_args(node,locator=True)
    if method=="filter" and set(kwargs)-{"has_text","has_not_text"}:raise ValueError("暂不支持复杂 filter")
    if method=="locator" and (not args or not isinstance(args[0],str) or len(args[0])>500):raise ValueError("定位器不合法")
    if SENSITIVE.search(json.dumps([args,kwargs],ensure_ascii=False)):raise ValueError("录制包含可能的登录凭据控件；请先登录、再录制")
    return [*locator_chain(node.func.value),{"method":method,"args":args,"kwargs":kwargs}]


def hash_program(program):
    core={k:v for k,v in program.items() if k!="hash"}
    return hashlib.sha256(json.dumps(core,sort_keys=True,ensure_ascii=False,separators=(",",":")).encode()).hexdigest()


def import_codegen(source, start_url, title, context_manifest=None):
    if len(source)>200000:raise ValueError("录制文件过大")
    tree=ast.parse(source)
    runs=[n for n in tree.body if isinstance(n,(ast.FunctionDef,ast.AsyncFunctionDef)) and n.name=="run"]
    if len(runs)!=1:raise ValueError("需要 Playwright Codegen 生成的 Python run 函数")
    entry=canonical_url(start_url); scope=origin(entry)
    steps=[];params=[];secret_values={}
    if valid_manifest(source,context_manifest) and context_manifest.get("gaps"):
        raise ValueError("原始录制包含暂未适配的弹窗、下载或其他页面事件；原始记录仍保留")
    proofs=evidence_for_source(source,context_manifest)
    def parameter(kind,value,target):
        name=f"{'file' if kind=='file' else 'field'}_{len(params)+1:03}"
        label=("附件 "+str(1+sum(p["kind"]=="file" for p in params)) if kind=="file" else "填写项 "+str(1+sum(p["kind"]=="text" for p in params)))
        if kind=="text" and target:
            loc=target[-1]
            hint=loc["kwargs"].get("name") if loc["method"]=="get_by_role" else (loc["args"][0] if loc["method"] in {"get_by_label","get_by_placeholder","get_by_test_id"} and loc["args"] else None)
            if isinstance(hint,str) and hint and len(hint)<=80 and hint!=value and not SENSITIVE.search(hint):label=hint
        params.append({"name":name,"kind":kind,"label":label})
        if kind=="text" and isinstance(value,str) and value:secret_values[value]=name
        return {"param":name}
    def replace(v):
        if isinstance(v,str):
            if v in secret_values:return {"param":secret_values[v]}
            if any(len(text)>=5 and text in v for text in secret_values):
                raise ValueError("控件定位包含原录制输入，请使用稳定控件重新录制")
        if isinstance(v,list):return [replace(x) for x in v]
        if isinstance(v,dict) and set(v)=={"regex","flags"}:
            if any(text in v["regex"] for text in secret_values if len(text)>=5):
                raise ValueError("正则定位包含原录制输入，需单独适配该定位")
            return v
        if isinstance(v,dict):return {k:replace(x) for k,x in v.items()}
        return v
    closed=False
    for line in runs[0].body:
        if isinstance(line,ast.Assign):
            if closed:raise ValueError("关闭页面后不能继续执行其他语句")
            if len(line.targets)!=1 or not isinstance(line.targets[0],ast.Name) or line.targets[0].id not in {"browser","context","page"}:
                raise ValueError("只支持单页 Codegen 录制")
            # Scaffold is never evaluated. Recognize only the official shape.
            value=line.value.value if isinstance(line.value,ast.Await) else line.value
            if isinstance(value,ast.Call) and isinstance(value.func,ast.Attribute) and value.func.attr in {"launch","new_context","launch_persistent_context","new_page"}:continue
            if isinstance(value,ast.Subscript) and isinstance(value.value,ast.Attribute) and value.value.attr=="pages":continue
            raise ValueError("未知 Codegen 初始化语句")
        if not isinstance(line,ast.Expr):raise ValueError("录制包含暂不支持的分支、弹窗或语句")
        call=line.value.value if isinstance(line.value,ast.Await) else line.value
        if not isinstance(call,ast.Call) or not isinstance(call.func,ast.Attribute):raise ValueError("未知录制语句")
        action=call.func.attr
        if action=="close" and isinstance(call.func.value,ast.Name) and call.func.value.id in {"page","context","browser"}:
            if call.args or call.keywords:raise ValueError("关闭窗口参数暂不支持")
            closed=True;continue
        if closed:raise ValueError("关闭页面后不能继续执行其他业务动作")
        if action not in ACTIONS:raise ValueError(f"未适配的 Codegen 动作：{action}")
        target=locator_chain(call.func.value)
        args,kwargs=call_args(call)
        if action=="goto":
            if target or len(args)!=1 or kwargs or origin(args[0])!=scope:raise ValueError("录制跳转超出当前站点或包含未支持的导航参数")
            args=[canonical_url(args[0])]
        elif not target:raise ValueError("需要明确的页面控件定位")
        if action in {"fill","select_option","set_input_files"}:
            if len(args)!=1 or kwargs:raise ValueError("该填写或上传形式暂未适配")
            if action=="set_input_files":
                # Do not keep the original filename/path, require a fresh upload.
                if isinstance(args[0],list):
                    if not args[0]:raise ValueError("空文件选择不支持")
                    args=[ [parameter("file",None,target) for _ in args[0]] ]
                else:args=[parameter("file",None,target)]
            else:
                if not isinstance(args[0],str):raise ValueError("请使用单值字段录制")
                args=[parameter("text",args[0],target)]
        elif action=="press":
            if len(args)!=1 or not supported_key(args[0]) or kwargs:raise ValueError(f"第 {line.lineno} 行：未适配的控件快捷键；保留原始录制")
        elif action not in {"goto"} and (args or kwargs):raise ValueError("暂不支持带额外参数的控件操作")
        if action!="goto":target=[{**link,"args":replace(link["args"]),"kwargs":replace(link["kwargs"])} for link in target]
        step={"id":str(len(steps)+1),"action":action,"target":target,"args":args,"kwargs":{}}
        proof=proofs.get(line.lineno)
        if proof and proof["action"]==action:step["contextEvidence"]=proof
        steps.append(step)
    if not steps or len(steps)>200:raise ValueError("没有可用的录制动作或动作过多")
    if steps[0]["action"]!="goto":steps.insert(0,{"id":"entry","action":"goto","target":[],"args":[entry],"kwargs":{}})
    # Remove repeated plaintext references in later selectors too. Parameters
    # themselves contain only names and labels, not the originally typed values.
    for s in steps:
        if s["action"]=="goto" and any(len(text)>=5 and text in s["args"][0] for text in secret_values):
            raise ValueError("录制导航包含原业务输入，请使用稳定入口")
        s["target"]=[{**link,"args":replace(link["args"]),"kwargs":replace(link["kwargs"])} for link in s["target"]]
    result={"version":2,"title":title.strip()[:120],"entry":entry,"steps":steps,"parameters":params,"submitStep":None}
    result["nativeSource"]=native_source(result)
    result["hash"]=hash_program(result)
    return result


def configure(program, labels, submit_step):
    if hash_program(program)!=program.get("hash"):raise ValueError("程序校验失败")
    result=json.loads(json.dumps(program))
    for p in result["parameters"]:
        label=labels.get(p["name"],p["label"])
        if not isinstance(label,str) or not label.strip() or len(label)>100:raise ValueError("参数名称不能为空")
        p["label"]=label
    if submit_step is not None:
        clicks=[s["id"] for s in result["steps"] if s["action"]=="click"]
        if submit_step not in clicks:raise ValueError("提交节点必须是已录制的明确点击")
        if result["steps"][-1]["id"]!=submit_step:raise ValueError("试验版仅支持最终点击作为外部提交；请在提交后结束录制")
    result["submitStep"]=submit_step
    result["hash"]=hash_program(result)
    return result


def resolve(value,params):
    if isinstance(value,dict) and set(value)=={"param"}:return params[value["param"]]
    if isinstance(value,dict) and set(value)=={"regex","flags"}:return re.compile(value["regex"],value["flags"])
    if isinstance(value,dict):return {k:resolve(v,params) for k,v in value.items()}
    if isinstance(value,list):return [resolve(x,params) for x in value]
    return value


def native_source(program):
    """Compile validated recording into ordinary async Playwright statements.

    The metadata is an import/inspection contract, not an execution opcode
    stream. Preserve all captured locator calls including explicit nth()/first().
    The only runtime hooks surround steps and resolve an actually ambiguous
    locator before the native Playwright call. Never execute the raw import.
    """
    def fmt(v):
        if isinstance(v,dict) and set(v)=={"param"} and isinstance(v["param"],str):
            return "params["+repr(v["param"])+"]"
        if isinstance(v,dict) and set(v)=={"regex","flags"} and isinstance(v["regex"],str) and type(v["flags"]) is int:
            return "re.compile("+repr(v["regex"])+", "+str(v["flags"])+")"
        if isinstance(v,list):return "["+", ".join(fmt(x) for x in v)+"]"
        if isinstance(v,(str,bool,int,type(None))):return repr(v)
        raise ValueError("原生脚本参数格式不支持")
    def args(s):
        for k in s["kwargs"]:
            if not isinstance(k,str) or not k.isidentifier() or k.startswith("_"):raise ValueError("脚本关键字不合法")
        return ", ".join([*(fmt(v) for v in s["args"]),*(k+"="+fmt(v) for k,v in s["kwargs"].items())])
    lines=["async def procedure(page, params, run):"]
    for s in program["steps"]:
        action=s["action"]
        if action not in ACTIONS:raise ValueError("原生脚本动作尚未适配")
        expr="page"
        for loc in s["target"]:
            method=loc["method"]
            if method not in LOCATORS|{"first","last"}:raise ValueError("原生脚本定位方式尚未适配")
            expr+="."+method+("" if method in {"first","last"} else "("+args(loc)+")")
        lines.append("    async with run.step("+repr(s["id"])+") as step:")
        if action=="goto":
            lines.append("        await step.before_navigation("+args(s)+")")
            lines.append("        await page.goto("+args(s)+")")
        else:
            lines.append("        target = await step.target("+expr+")")
            lines.append("        await step.before_action()")
            lines.append("        await target."+action+"("+args(s)+")")
            lines.append("        await step.returned()")
    return "\n".join(lines)+"\n"

def compile_native(program):
    # Deterministically regenerate from the validated import, then check the
    # stored script. No raw user Python, imports, eval expressions or globals.
    source=native_source(program)
    if program.get("nativeSource") is not None and program["nativeSource"]!=source:
        raise ValueError("保留的原生脚本与录制契约不一致")
    namespace={"__builtins__":{},"re":re}
    exec(compile(source,"<recorded-playwright>","exec"),namespace,namespace)
    return namespace["procedure"]

def as_python(program):
    return "# Native Playwright procedure; run supplies execution receipts and ambiguity handling.\nimport re\n\n"+native_source(program)

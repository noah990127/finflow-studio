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

SENSITIVE=re.compile(r"password|passwd|passcode|one.time|otp|credential|secret|验证码|密码",re.I)
# Legacy v1/v2 serialized records only: new recordings never use this list.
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

def hash_program(program):
    core={k:v for k,v in program.items() if k!="hash"}
    return hashlib.sha256(json.dumps(core,sort_keys=True,ensure_ascii=False,separators=(",",":")).encode()).hexdigest()


def import_codegen(source, start_url, title, context_manifest=None, business_start_line=None,field_hashes=None):
    from .native_program import import_native
    return import_native(source,start_url,title,context_manifest,business_start_line,field_hashes)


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
    if program.get("version",1)>=3:
        from .native_program import hooked_source
        return hooked_source(program)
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

def compile_native(program, *, prepared_count=0):
    # Deterministically regenerate from the validated import, then check the
    # stored script. No raw user Python, imports, eval expressions or globals.
    source=native_source(program)
    if program.get("nativeSource") is not None and program["nativeSource"]!=source:
        raise ValueError("保留的原生脚本与录制契约不一致")
    # First verify the untouched saved source. Only the runtime copy may
    # acknowledge navigation already performed by the login window.
    if prepared_count and program.get("version",1)>=3:
        from .native_program import hooked_source
        source=hooked_source(program, prepared_count=prepared_count)
    namespace={"__builtins__":{},"re":re}
    exec(compile(source,"<recorded-playwright>","exec"),namespace,namespace)
    return namespace["procedure"]

def as_python(program):
    return "# Native Playwright procedure; run supplies execution receipts and ambiguity handling.\nimport re\n\n"+native_source(program)


def guided_hashes(fields):
    return {key:hashlib.sha256(text.replace("\r\n","\n").strip().encode()).hexdigest()
            for key,text in fields.items()}


def check_guided_inputs(program, manifest, expected_files, hashes):
    """Use the same checks in the in-page preview and the durable archive."""
    if expected_files:
        count=sum(p["kind"]=="file" for p in program["parameters"])
        observed=sum(len(e.get("files",[])) for e in (manifest or {}).get("actions",[])
                     if e.get("action")=="set_input_files")
        if count!=expected_files or observed!=count:
            raise ValueError("未完整记录本轮附件。请核对网页实际结果，不要重复提交。")
    if "body" in hashes and not any(p.get("workflowField")=="body" for p in program["parameters"]):
        raise ValueError("未记录完整正文。网页里即使有文字，下次也无法自动填写。还没发送，请点「继续示范」，在空白正文框选择「正文」。已发送或不确定，请保留记录并停止，到「已发送」核对本次邮件，勿重发。")
    if "recipient" not in hashes:
        return
    if not program.get("submitStep"):
        raise ValueError("没有识别到发送按钮。请先查看「已发送」。已发送或不确定时，请保留记录并停止，勿重复发送。")
    # A search/login form encountered before composition cannot stand in for
    # sending the completed message. Only inspect bound task fields and files.
    inputs = {p["name"] for p in program["parameters"] if p.get("workflowField") or p["kind"] == "file"}
    submitted = False
    for step in program["steps"]:
        if step["id"] == program["submitStep"]:
            submitted = True
        elif submitted and (step["action"] == "set_input_files" or any(
                isinstance(arg,dict) and arg.get("param") in inputs for arg in step["args"])):
            raise ValueError("记录的提交早于本轮填写或上传，无法确认发送顺序。请核对「已发送」，勿重复发送。")

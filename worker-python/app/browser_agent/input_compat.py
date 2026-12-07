"""Version-checked browser-use input compatibility, shared by agent and replay."""
import ast
import inspect
import textwrap
from dataclasses import dataclass
from contextvars import ContextVar
from importlib.metadata import version

from .interaction import BrowserTaskFailure

_checks = ContextVar("browser_input_checks", default=None)
_installed = False
_BLUR = "{ type: 'blur', bubbles: true, cancelable: true }"

# Keep values in the page, never in diagnostic messages. Ignore detached fields
# and later user edits; do not move focus merely to validate an input.
WATCH = """function() {
    if (!('value' in this) || this.type === 'password' ||
        /one-time-code|password/.test(this.autocomplete || '')) return false;
    const state = {expected: this.value, lost: false};
    this.__studioInputCheck = state;
    this.addEventListener('input', () => { state.expected = this.value; }, {once:true});
    const onBlur = (event) => {
        if (!event.isTrusted) return;
        this.removeEventListener('blur', onBlur);
        const expected = state.expected;
        setTimeout(() => {
            if (this.isConnected && expected && !this.value) state.lost = true;
        }, 0);
    };
    this.addEventListener('blur', onBlur);
    return true;
}"""
CHECK = """function() {
    return !!(this.isConnected && this.__studioInputCheck?.lost);
}"""


def framework_script(method):
    tree = ast.parse(textwrap.dedent(inspect.getsource(method)))
    scripts = [node.value.value for node in ast.walk(tree)
               if isinstance(node, ast.Assign) and isinstance(node.value, ast.Constant)
               and isinstance(node.value.value, str)
               and any(isinstance(t, ast.Name) and t.id == 'framework_events_script' for t in node.targets)]
    if len(scripts) != 1 or scripts[0].count(_BLUR) != 1:
        raise RuntimeError("browser-use input compatibility changed; review adapter before running tasks")
    return scripts[0].replace(_BLUR, "")


async def call(session, object_id, script):
    return await session.cdp_client.send.Runtime.callFunctionOn(
        params={"objectId": object_id, "functionDeclaration": script, "returnByValue": True},
        session_id=session.session_id)


@dataclass(frozen=True)
class FieldReceipt:
    session: object
    object_id: str
    identity: tuple
    label: str
    lookup: bool=False
    scope: str|None=None
    def __iter__(self):
        yield self.session
        yield self.object_id


async def bound_field_receipt(browser, index):
    """Bind the actual target before input; no fallback to the focused field.

    Capture only a transient CDP object reference, never field contents in
    history. A detached/replaced or unidentifiable element must be re-observed.
    """
    node=await browser.get_element_by_index(index)
    if node is None:
        raise ValueError("目标输入控件已变化，请刷新后重新选择")
    session=await browser.get_or_create_cdp_session(target_id=node.target_id,focus=False)
    raw=await session.cdp_client.send.DOM.resolveNode(
        params={"backendNodeId":node.backend_node_id},session_id=session.session_id)
    object_id=raw.get("object",{}).get("objectId")
    if not object_id:
        raise ValueError("无法确认目标输入控件，请刷新后重试")
    attrs=getattr(node,'attributes',{}) or {}
    label=str(attrs.get('aria-label') or attrs.get('name') or attrs.get('id') or '').strip()
    # Use observed semantic input type/role and accessible search context;
    # not an agent-supplied flag. Auxiliary fields cannot replace business slots.
    import re
    descriptor=" ".join(str(attrs.get(k,"")) for k in ("placeholder","aria-label","name"))
    lookup=(attrs.get("type")=="search" or attrs.get("role")=="searchbox" or bool(re.search(r"(?i)\b(search|filter|find)\b|搜索|筛选|查找",descriptor)))
    return FieldReceipt(session,object_id,(getattr(node,'target_id',None),node.backend_node_id),label,lookup,str(getattr(node,'target_id',None)))


async def verify_bound_field(receipt, expected):
    session,object_id=receipt
    # Read the same node, not another active or similarly named element.
    raw=await call(session,object_id,"""function() {
        if (!this.isConnected || this.type === 'password' ||
            /one-time-code|password/.test(this.autocomplete || '')) return null;
        if (typeof this.value === 'string') return this.value;
        if (this.isContentEditable) return this.innerText;
        return null;
    }""")
    if raw.get("exceptionDetails"):
        return False
    actual=raw.get("result",{}).get("value")
    def normalize(v):
        return " ".join(v.replace("\u00a0"," ").split())
    return isinstance(actual,str) and normalize(actual)==normalize(expected)


# Final check includes committed token widgets, not just the transient input
# value observed immediately after typing. Exact token values only, never
# substrings of the surrounding form or suggestions from a popup.
_FINAL_FIELD_SCRIPT = r"""function() {
  if (!this.isConnected || this.type==='password' || /one-time-code|password/.test(this.autocomplete||'')) return null;
  const norm=s=>(s||'').trim().replace(/\s+/g,' ');
  const visible=e=>e.getClientRects().length>0 && getComputedStyle(e).visibility==='visible' && getComputedStyle(e).display!=='none';
  const value=typeof this.value==='string'?this.value:this.isContentEditable?this.innerText:null;
  if(value===null) return null;
  let tokens=[];
  if(typeof this.value==='string') {
    for(let box=this.parentElement,depth=0;box&&depth<4;box=box.parentElement,depth++){
      if(box===document.body || box.tagName==='FORM') break;
      const inputs=[...box.querySelectorAll('input:not([type="hidden"]),textarea,[contenteditable="true"]')].filter(visible);
      if(inputs.some(el=>el!==this) || !inputs.includes(this)) break;
      const candidates=[...box.querySelectorAll('[data-value],[data-email],[title],[aria-selected="true"],[class*="chip" i],[class*="token" i],[class*="tag" i]')].filter(el=>{
        if(el===this || el.contains(this) || !visible(el) || el.closest('[role="listbox"],[role="menu"],[role="tree"],[role="option"]')) return false;
        const removable=[...el.querySelectorAll('button,[role="button"],[aria-label],[title]')].some(c=>visible(c)&&/^(remove|clear|delete|close|移除|删除|关闭|×|✕)([ :].*)?$/i.test(norm(c.getAttribute('aria-label')||c.title||c.innerText)));
        const explicit=el.hasAttribute('data-value')||el.hasAttribute('data-email')|| (el.hasAttribute('title') && !!(el.compareDocumentPosition(this)&Node.DOCUMENT_POSITION_FOLLOWING) && el.parentElement===this.parentElement);
        return explicit||removable||/chip|token|tag/i.test(el.className?.toString()||'');
      });
      // Prefer the outer committed chip, not repeated descendants.
      const roots=candidates.filter(el=>!candidates.some(p=>p!==el&&p.contains(el)));
      tokens=roots.map(el=>{
        const controlTexts=[...el.querySelectorAll('button,[role="button"]')].map(c=>norm(c.innerText)).filter(Boolean);
        let display=norm(el.innerText);
        for(const t of controlTexts) if(display.endsWith(t)) display=display.slice(0,-t.length).trim();
        display=display.replace(/[×✕]$/,'').trim();
        return {display,values:[el.getAttribute('data-value'),el.getAttribute('data-email'),el.getAttribute('title')].filter(Boolean)};
      });
      if(tokens.length) break;
    }
  }
  return {value, tokens, expanded:this.getAttribute('aria-expanded')==='true'};
}"""


def final_field_matches(observed,expected):
    def norm(v):return " ".join(v.replace("\u00a0"," ").split()) if isinstance(v,str) else None
    if not isinstance(observed,dict) or not isinstance(observed.get('tokens'),list) or observed.get('expanded'):
        return False
    expected=norm(expected);actual=norm(observed.get('value'));tokens=observed['tokens']
    if not tokens:
        return actual is not None and actual==expected
    # Committed selections must be complete and unique. Extra chips or
    # residual draft text are a mismatch, even if one token is correct.
    if actual!='' or len(tokens)!=1 or not expected:
        return False
    token=tokens[0]
    if not isinstance(token,dict):return False
    display=norm(token.get('display')) or ''
    if display==expected:return True
    # A titled token may use a short display name. Reject a corrupted chip
    # that concatenates the intended value with other content.
    if expected in display or ('@' in expected and '@' in display):return False
    return any(norm(v)==expected for v in token.get('values',[]))


async def verify_final_bound_field(receipt,expected):
    try:
        session,object_id=receipt
        raw=await call(session,object_id,_FINAL_FIELD_SCRIPT)
        if raw.get('exceptionDetails'):return False
        return final_field_matches(raw.get('result',{}).get('value'),expected)
    except Exception:
        return False



async def reobserve_field(browser, previous):
    label=getattr(previous,'label','')
    if not label or not hasattr(browser,'get_browser_state_summary'):return None
    try:
        state=await browser.get_browser_state_summary(include_screenshot=False)
        matches=[]
        for index,node in state.dom_state.selector_map.items():
            attrs=getattr(node,'attributes',{}) or {}
            current=str(attrs.get('aria-label') or attrs.get('name') or attrs.get('id') or '').strip()
            if current.casefold()!=label.casefold():continue
            if getattr(previous,'scope',None) and str(getattr(node,'target_id',None))!=previous.scope:continue
            if str(getattr(node,'node_name','')).upper() not in {'INPUT','TEXTAREA','SELECT'} and attrs.get('contenteditable')!='true':continue
            matches.append(index)
        if len(matches)!=1:return None
        return await bound_field_receipt(browser,matches[0])
    except Exception:
        return None


def install():
    global _installed
    if _installed:
        return
    if version("browser-use") != "0.13.14":
        raise RuntimeError("Unsupported browser-use version: input compatibility requires review")
    from browser_use.browser.watchdogs.default_action_watchdog import DefaultActionWatchdog
    script = framework_script(DefaultActionWatchdog._trigger_framework_events)
    original_input = DefaultActionWatchdog._input_text_element_node_impl
    if list(inspect.signature(original_input).parameters) != ['self', 'element_node', 'text', 'clear', 'is_sensitive']:
        raise RuntimeError("browser-use input signature changed; review compatibility adapter")

    # A field that echoes an old value plus the requested replacement is
    # not a successful write. Do not mark the binding consumed or permit a
    # final submission based on the attempted keystrokes.
    def concatenated(actual, expected):
        if not isinstance(actual, str) or not expected:
            return False
        return actual != expected and len(actual) > len(expected) and (
            actual.startswith(expected) or actual.endswith(expected))

    async def input_text(self, element_node, text, clear=True, is_sensitive=False):
        result = await original_input(self, element_node, text, clear, is_sensitive)
        # Append mode and formatter differences are valid. A requested nonempty
        # replacement becoming empty is not; never echo values in this error.
        if not is_sensitive and clear and text and isinstance(result, dict):
            actual = result.get('actual_value')
            if actual == '':
                raise BrowserTaskFailure('INPUT_VALUE_LOST', '输入内容未保留；请检查页面，操作未自动重试。')
            if concatenated(actual, text):
                raise BrowserTaskFailure('INPUT_VALUE_MISMATCH', '实际字段仍包含旧输入；未确认本次填写，禁止提交，需修正字段。')
        return result

    async def trigger(self, object_id, cdp_session):
        result = await call(cdp_session, object_id, script)
        if result.get("exceptionDetails") or not result.get("result", {}).get("value"):
            raise BrowserTaskFailure("INPUT_EVENT_FAILED", "输入事件处理失败；请检查页面，操作未自动重试。")
        result = await call(cdp_session, object_id, WATCH)
        checks = _checks.get()
        if checks is not None and result.get("result", {}).get("value"):
            checks.append((cdp_session, object_id))

    DefaultActionWatchdog._trigger_framework_events = trigger
    DefaultActionWatchdog._input_text_element_node_impl = input_text
    _installed = True


def begin_checks():
    return _checks.set([])


def end_checks(token):
    _checks.reset(token)


async def verify_inputs():
    checks = _checks.get()
    if not checks:
        return
    for session, object_id in list(checks):
        try:
            result = await call(session, object_id, CHECK)
        except Exception as exc:
            # Navigation destroys old DOM handles. Other transport failures must
            # stop execution, not silently permit a subsequent submission.
            if any(s in str(exc) for s in ("Could not find object", "Cannot find context", "Cannot find object")):
                checks.remove((session, object_id))
                continue
            raise BrowserTaskFailure("INPUT_CHECK_FAILED", "无法核验输入状态；请检查页面，不要重复提交。") from exc
        if result.get("result", {}).get("value"):
            raise BrowserTaskFailure("INPUT_VALUE_LOST", "输入内容在切换焦点后丢失；已停止后续操作，请检查页面，不要重复提交。")
        if result.get("exceptionDetails"):
            raise BrowserTaskFailure("INPUT_CHECK_FAILED", "无法核验输入状态；请检查页面，不要重复提交。")

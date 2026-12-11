"""Structural, value-free context evidence. No arbitrary scripts or guesses."""
import hashlib
import json

# No input values, visible text, screenshots, cookies or page HTML. Attributes
# are hashed below before persistence. Never use an ordinal as a fallback.
DESCRIBE_JS = r"""el => {
 const node = e => {
   if (!(e instanceof Element)) return null;
   const attrs = {};
   for (const k of ['id','data-testid','data-test-id','name','role','aria-label','type','class']) {
     const v = e.getAttribute(k); if (v && v.length <= 300) attrs[k] = k==='class' ? v.split(/\s+/).filter(Boolean).sort().join(' ') : v;
   }
   return {tag:e.tagName.toLowerCase(), attrs};
 };
 const chain = e => { const a=[]; for(let n=e;n&&a.length<6;n=n.parentElement){let v=node(n);if(v)a.push(v)}return a; };
 return {chain:chain(el), connected:el.isConnected, selected:el.getAttribute('aria-selected'),
   expanded:el.getAttribute('aria-expanded'), pressed:el.getAttribute('aria-pressed'),
   checked:typeof el.checked==='boolean'?el.checked:null, childCount:el.childElementCount,
   parentChildCount:el.parentElement?.childElementCount??null, active:document.activeElement===el};
}"""

def fingerprint_chain(raw):
    if not isinstance(raw,list) or not raw:return []
    out=[]
    for item in raw[:6]:
        if not isinstance(item,dict) or not isinstance(item.get("tag"),str):return []
        attrs=item.get("attrs",{})
        if not isinstance(attrs,dict):return []
        clean={k:hashlib.sha256(v.encode()).hexdigest() for k,v in attrs.items()
               if k in {"id","data-testid","data-test-id","name","role","aria-label","type","class"}
               and isinstance(v,str) and len(v)<=300}
        out.append({"tag":item["tag"][:40],"attrs":clean})
    return out

def normalize_state(raw):
    if not isinstance(raw,dict):return None
    chain=fingerprint_chain(raw.get("chain"))
    if not chain:return None
    state={"chain":chain}
    for key in ("connected","selected","expanded","pressed","checked","childCount","parentChildCount","active"):
        value=raw.get(key)
        if value is None or isinstance(value,bool) or type(value) is int or value in ("true","false","mixed"):
            state[key]=value
    return state

def anchored(chain):
    return any(node.get("attrs") for node in chain[:5])

def context_depth(recorded,live):
    # The first recorded event-path item is the actual clicked node; later
    # items are its ancestors. Retain that distinction for nested markup.
    if not isinstance(recorded,list) or not isinstance(live,dict):return None
    current=live.get("chain",[])
    if not current or not anchored(current):return None
    for index,item in enumerate(recorded):
        if isinstance(item,dict) and anchored(item.get("chain",[])) and item.get("chain")==current:
            return index
    return None

def relaxed_context_depth(recorded,live):
    # Dynamic CSS classes can change with hover, focus or async rendering.
    # A relaxed match requires same tag path, no conflicting semantic anchor,
    # and at least two distinct unchanged anchored nodes (or a stable direct ID).
    # Do not rank independent candidates by a score; ambiguity remains blocked.
    if not isinstance(live,dict) or not isinstance(recorded,list):return None
    current=live.get("chain",[])
    if not current:return None
    stronger={"id","data-testid","data-test-id","name","role","aria-label","type"}
    for depth,item in enumerate(recorded):
        if not isinstance(item,dict):continue
        old=item.get("chain",[])
        if len(old)!=len(current) or len(old)<2 or [n["tag"] for n in old]!=[n["tag"] for n in current]:continue
        equal=set();conflict=False;direct=False
        for i,(a,b) in enumerate(zip(old,current)):
            aa=a.get("attrs",{});bb=b.get("attrs",{})
            if any(aa[k]!=bb[k] for k in stronger & aa.keys() & bb.keys()):
                conflict=True;break
            for k in aa.keys() & bb.keys():
                if aa[k]==bb[k]:
                    equal.add((k,aa[k]))
                    if i==0 and k in {"id","data-testid","data-test-id"}:direct=True
        if not conflict and (direct or len(equal)>=2):return depth
    return None

def matches_context(recorded,live):
    return context_depth(recorded,live) is not None

def observed_change(before,after):
    if before is None or after is None:return "UNKNOWN"
    return "CHANGED" if before!=after else "NO_OBSERVED_CHANGE"

def candidate_chain(step):
    target=step["target"]
    if step.get("contextEvidence") and target and target[-1]["method"] in {"nth","first","last"}:
        return target[:-1]
    return target

def source_hash(source):
    return hashlib.sha256(source.encode("utf-8") if isinstance(source,str) else source).hexdigest()

def valid_manifest(source,manifest):
    return isinstance(manifest,dict) and manifest.get("sourceHash")==source_hash(source)

def evidence_for_source(source,manifest):
    if not valid_manifest(source,manifest):return {}
    actions=manifest.get("actions")
    if not isinstance(actions,list) or len(actions)>200:return {}
    result={}
    for x in actions:
        if not isinstance(x,dict) or type(x.get("line")) is not int or x.get("action") not in {"click","dblclick"}:continue
        before=x.get("before")
        if not isinstance(before,list) or not before or not all(isinstance(a,dict) and isinstance(a.get("chain"),list) for a in before):continue
        # The manifest is generated locally by the recorder, not imported from
        # arbitrary caller content; still require a matching source digest.
        result[x["line"]]={"action":x["action"],"before":before,"after":x.get("after"),
                           "observedChange":observed_change(before,x.get("after")),"source":"trusted-browser-event"}
        if x.get("icon") and x["action"]=="click":
            result[x["line"]]["icon"]=x["icon"]
    return result

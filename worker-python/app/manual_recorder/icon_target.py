"""Capture and resolve painted points on small inline SVG icons only."""
import asyncio
import time
from .context_evidence import source_hash

# A path's bounding box center need not be painted. Pair the relative point
# with the graphic and its owning control; never store viewport coordinates,
# raw labels, or arbitrary SVG markup. Skip charts and embedded controls.
ICON_JS = r"""svg => {
    if (!svg || svg.localName!=='svg' || svg.ownerSVGElement ||
        svg.querySelector('a,foreignObject,script,[role=button],[onclick]')) return null
    const box=svg.getBoundingClientRect()
    if (box.width<2 || box.width>160 || box.height<2 || box.height>160 ||
        !svg.getClientRects().length || getComputedStyle(svg).visibility!=='visible') return null
    const parts=svg.querySelectorAll('path,rect,circle,ellipse,polygon,polyline,line')
    if (!parts.length || parts.length>24) return null
    const geometry=Array.from(parts,p=>[p.localName,...['d','points','x','y','width','height','cx','cy','r','rx','ry','x1','x2','y1','y2','transform'].map(k=>p.getAttribute(k))])
    let label='', role=''
    for(let n=svg,i=0; n && i<5 && !n.matches('body,form,html'); n=n.parentElement,i++){
        const control=n.matches('button,a,[role=button],[role=link],[onclick]')
        const text=(n.getAttribute('aria-label') || n.getAttribute('title') ||
                    ((control || n.childElementCount<=3) && n.innerText) || '').trim()
        if(text && text.length<=80){label=text;role=n.getAttribute('role')||n.localName;break}
        if(control)break
    }
    const key=JSON.stringify([svg.getAttribute('viewBox'),geometry,label,role])
    return key.length<=12000 ? key : null
}"""

CAPTURE_ICON = """(e,el) => {
    const svg=el.ownerSVGElement
    if(!svg || !el.matches('path,rect,circle,ellipse,polygon,polyline,line'))return null
    const key=("""+ICON_JS+""")(svg)
    if(!key)return null
    const r=svg.getBoundingClientRect()
    return {key,x:(e.clientX-r.left)/r.width,y:(e.clientY-r.top)/r.height,
            part:Array.from(svg.querySelectorAll('*')).indexOf(el)}
}"""


def recorded_icon(raw):
    if not isinstance(raw,dict) or not isinstance(raw.get("key"),str) or len(raw["key"])>12000:
        return None
    if type(raw.get("part")) is not int or not 0<=raw["part"]<128:
        return None
    if not all(type(raw.get(k)) in (int,float) and 0<raw[k]<1 for k in ("x","y")):
        return None
    return {"digest":source_hash(raw["key"]), "part":raw["part"], "x":raw["x"], "y":raw["y"]}


_HIT = """(svg,point) => {
    const r=svg.getBoundingClientRect()
    const x=r.left+r.width*point.x,y=r.top+r.height*point.y
    const target=svg.querySelectorAll('*')[point.part]
    if (!target || document.elementFromPoint(x,y)!==target) return null
    return {x:x-r.left-svg.clientLeft, y:y-r.top-svg.clientTop}
}"""


async def resolve_icon(page, point, timeout):
    """An ordinal is never enough to distinguish two identical icons."""
    deadline=time.monotonic()+timeout/1000
    icons=page.locator("svg")
    problem="没有找到示范时的图标"
    while time.monotonic()<deadline:
        keys=await icons.evaluate_all("nodes=>nodes.map("+ICON_JS+")")
        matches=[i for i,k in enumerate(keys) if k and source_hash(k)==point["digest"]]
        if len(matches)==1:
            # Pin before checking. Layout changes cannot redirect a later click
            # to the element that happens to take over this ordinal.
            handle=await icons.nth(matches[0]).element_handle(timeout=timeout)
            try:
                await handle.scroll_into_view_if_needed(timeout=timeout)
                key=await handle.evaluate(ICON_JS)
                position=await handle.evaluate(_HIT,point)
                if key and source_hash(key)==point["digest"] and position:
                    return handle, position
                problem="图标被遮挡或原点击位置已变化"
            except Exception:
                await handle.dispose()
                raise
            await handle.dispose()
        else:
            problem="有多个相同的图标，无法确认目标" if matches else "没有找到示范时的图标"
        await asyncio.sleep(.15)
    raise ValueError(problem+"，未点击")

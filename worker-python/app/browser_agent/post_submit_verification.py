"""Keep execution and receipt discovery separate after an external write."""
import copy

# Receipt navigation is not a business output. A frozen list-row selector
# refers to the previous run's record and must not identify the new result.
RECEIPT_NAVIGATION = {"wait", "navigate", "workflow_navigate", "workflow_tab",
                      "go_back", "scroll", "find_elements", "find_text", "search_page", "dropdown_options"}


def split_receipt_navigation(history):
    """Return a non-mutating executable history and number of replaced actions.

    Only replace a purely observational suffix after the final explicit write.
    Preserve any meaningful extraction, output creation, or additional business
    action; these cannot be silently removed from a fixed procedure.
    """
    flat = [(i,j,a) for i,step in enumerate(history.get("history",[]))
            for j,a in enumerate(step.get("model_output",{}).get("action",[]))]
    writes = [(i,j) for i,j,a in flat if any(
        k in {"workflow_click","workflow_keys"} and v.get("effect")=="write" for k,v in a.items())]
    if not writes:
        return history,0
    i,j=writes[-1]
    suffix=[a for si,aj,a in flat if (si,aj)>(i,j)]
    def observational(a):
        if len(a)!=1:return False
        k,v=next(iter(a.items()))
        return k in RECEIPT_NAVIGATION or k=="workflow_click" and v.get("effect")=="read"
    if not suffix or not all(observational(a) for a in suffix):
        return history,0
    result=copy.deepcopy(history)
    result["history"]=result["history"][:i+1]
    last=result["history"][-1]
    last["model_output"]["action"]=last["model_output"]["action"][:j+1]
    last["state"]["interacted_element"]=last["state"]["interacted_element"][:j+1]
    return result,len(suffix)


async def verify_with_inspection(verify, inspect):
    """Try current confirmation; if missing, rediscover evidence without writes."""
    from .interaction import BrowserTaskFailure
    try:
        return await verify()
    except BrowserTaskFailure as failure:
        if failure.code!="OUTCOME_NOT_VERIFIED":raise
    await inspect()
    return await verify()


async def fresh_receipt_entry(browser, url):
    """Open only the original approved entry in a fresh tab (new document).
    Never reload a potentially submitted POST/form or repeat a write action.
    """
    from .procedure import entry_url
    from .interaction import BrowserTaskFailure
    from browser_use.browser.events import NavigateToUrlEvent
    from urllib.parse import urlsplit
    import asyncio
    entry=entry_url(url)
    parts=urlsplit(entry)
    if parts.scheme not in {"http","https"} or not parts.hostname or parts.username or parts.password:
        raise BrowserTaskFailure("OUTCOME_NOT_VERIFIED","原业务入口无法安全核对；未重新提交")
    try:
        async with asyncio.timeout(25):
            event=browser.event_bus.dispatch(NavigateToUrlEvent(url=entry,new_tab=True))
            await event
            await event.event_result(raise_if_any=True,raise_if_none=False)
    except Exception:
        raise BrowserTaskFailure("OUTCOME_NOT_VERIFIED","已派发提交，但无法刷新实际业务记录；未重新提交") from None

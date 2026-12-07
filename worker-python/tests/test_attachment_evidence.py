import pytest
from types import SimpleNamespace as NS
from unittest.mock import AsyncMock
from app.browser_agent.attachment_evidence import AttachmentCheckpoint, inspect_snapshot, STYLES


def snapshot(texts=(), *, url="https://example.org/mail", frame="root", hidden=(), other=()):
    strings=[]
    def s(value):
        if value not in strings:strings.append(value)
        return strings.index(value)
    nodes={"parentIndex":[-1,0,1,0],"nodeName":[s("HTML"),s("FORM"),s("INPUT"),s("DIV")],
           "backendNodeId":[1,2,24,3],"attributes":[[],[],[s("type"),s("file")],[]]}
    layout={"nodeIndex":[],"bounds":[],"text":[],"styles":[]}
    for i,(value,parent) in enumerate([(v,1) for v in texts]+[(v,3) for v in other]):
        n=len(nodes["parentIndex"])
        nodes["parentIndex"].append(parent);nodes["nodeName"].append(s("#text"));nodes["backendNodeId"].append(100+n);nodes["attributes"].append([])
        layout["nodeIndex"].append(n);layout["bounds"].append([1,1,200,20]);layout["text"].append(s(value));layout["styles"].append([s("block"),s("hidden" if i in hidden else "visible"),s("1")])
    return {"strings":strings,"documents":[{"documentURL":s(url),"frameId":s(frame),"nodes":nodes,"layout":layout}]}


def test_real_layout_scope_rejects_stale_hidden_and_unrelated_names():
    names={"one":"报告.md","two":"缺口.md"};hosts={"example.org"}
    base=inspect_snapshot(snapshot(["报告.md"]),names,backend_node=24,hosts=hosts)
    assert base.counts=={"one":1,"two":0}
    current=inspect_snapshot(snapshot(["报告.md","缺口.md.bak","缺口.md"],hidden=[2],other=["缺口.md"]),names,previous=base,hosts=hosts)
    assert current.counts==base.counts
    with pytest.raises(ValueError):
        inspect_snapshot(snapshot(["报告.md","缺口.md"],frame="different"),names,previous=base,hosts=hosts)


@pytest.mark.asyncio
async def test_blocked_checkpoints_stop_repeated_attempts_without_submitting(monkeypatch):
    monkeypatch.setattr("app.browser_agent.attachment_evidence.POLL_DELAYS",(0,0,0))
    names={"one":"报告.md","two":"缺口.md"}
    c=AttachmentCheckpoint(names,{"example.org"})
    raw=AsyncMock(side_effect=[snapshot(),snapshot(["报告.md","上传中"]),snapshot(["报告.md"]),snapshot(["报告.md"])])
    session=NS(session_id="a",cdp_client=NS(send=NS(DOMSnapshot=NS(captureSnapshot=raw))))
    browser=NS(agent_focus_target_id="tab")
    await c.prepare(NS(backend_node_id=24),session,browser)
    c.selected.update(names)
    with pytest.raises(ValueError,match="未派发"):
        await c.verify(browser)
    assert c.failure().code=="ATTACHMENT_VERIFICATION_BLOCKED"
    assert c.status()["submissionState"]=="NOT_DISPATCHED"
    assert c.status()["phase"]=="BLOCKED"
    calls=raw.await_count
    with pytest.raises(ValueError):await c.verify(browser)
    assert raw.await_count==calls


@pytest.mark.asyncio
async def test_two_stable_visible_layout_samples_are_required(monkeypatch):
    monkeypatch.setattr("app.browser_agent.attachment_evidence.POLL_DELAYS",(0,0,0,0))
    names={"one":"报告.md","two":"缺口.md"}
    target=snapshot(["报告.md","缺口.md"])
    raw=AsyncMock(side_effect=[snapshot(),target,snapshot(["报告.md"]),target,target])
    session=NS(session_id="a",cdp_client=NS(send=NS(DOMSnapshot=NS(captureSnapshot=raw))))
    c=AttachmentCheckpoint(names,{"example.org"})
    browser=NS(agent_focus_target_id="tab")
    await c.prepare(NS(backend_node_id=24),session,browser)
    c.selected.update(names)
    await c.verify(browser)
    assert c.verified==set(names)
    assert c.status()["phase"]=="VERIFIED"
    assert raw.await_count==5


@pytest.mark.asyncio
async def test_read_only_handoff_rechecks_original_draft_without_selecting_again(monkeypatch):
    monkeypatch.setattr('app.browser_agent.attachment_evidence.POLL_DELAYS',(0,0))
    names={'one':'报告.md'}
    raw=AsyncMock(side_effect=[snapshot(),snapshot(),snapshot(),snapshot(['报告.md']),snapshot(['报告.md'])])
    session=NS(session_id='a',cdp_client=NS(send=NS(DOMSnapshot=NS(captureSnapshot=raw))))
    browser=NS(agent_focus_target_id='tab')
    c=AttachmentCheckpoint(names,{'example.org'})
    await c.prepare(NS(backend_node_id=24),session,browser)
    c.selected.update(names);c.attempted.update(names)
    with pytest.raises(ValueError):await c.verify(browser)
    assert await c.recheck_after_handoff(browser)
    assert c.verified==set(names) and c.submission=='NOT_DISPATCHED'
    assert c.attempted==set(names)
    c.submission='DISPATCHED'
    calls=raw.await_count
    assert not await c.recheck_after_handoff(browser)
    assert raw.await_count==calls


def test_rendered_attachment_chip_supports_clipped_text_and_full_name_attribute():
    names={"one":"采购业务流程图.md","two":"采购业务缺口报告.md","three":"采购业务梳理报告.md"}
    base=inspect_snapshot(snapshot(),names,backend_node=24,hosts={"example.org"})
    current=snapshot(["采购业务流…","采购业务缺…","采购业务梳…"])
    strings=current["strings"]; doc=current["documents"][0]; nodes=doc["nodes"]
    def s(v):
        if v not in strings:strings.append(v)
        return strings.index(v)
    for index,name in zip(range(4,7),names.values()):
        nodes["nodeName"][index]=s("SPAN")
        nodes["attributes"][index]=[s("title"),s(name)]
    surface=inspect_snapshot(current,names,previous=base,hosts={"example.org"})
    assert surface.counts==dict.fromkeys(names,1)
    doc["layout"]["styles"][1]=[s("block"),s("hidden"),s("1")]
    hidden=inspect_snapshot(current,names,previous=base,hosts={"example.org"})
    assert hidden.counts=={"one":1,"two":0,"three":1}


def test_visible_title_and_same_filename_text_do_not_double_count():
    names={"one":"报告.md"}
    current=snapshot(["报告.md"])
    strings=current["strings"];doc=current["documents"][0];nodes=doc["nodes"]
    def s(v):
        if v not in strings:strings.append(v)
        return strings.index(v)
    # Add rendered parent with a full-name title.
    n=len(nodes["parentIndex"])
    nodes["parentIndex"].append(1);nodes["parentIndex"][4]=n
    nodes["nodeName"].append(s("SPAN"));nodes["backendNodeId"].append(90)
    nodes["attributes"].append([s("title"),s("报告.md")])
    for key,value in {"nodeIndex":n,"bounds":[1,1,200,20],"text":s(""),"styles":[s("block"),s("visible"),s("1")]}.items():
        doc["layout"][key].append(value)
    surface=inspect_snapshot(current,names,backend_node=24,hosts={"example.org"})
    assert surface.counts=={"one":1}


@pytest.mark.asyncio
async def test_checkpoint_recovery_waits_read_only_and_resumes_without_reupload(monkeypatch):
    from app.browser_agent.attachment_evidence import recover_draft_evidence
    monkeypatch.setattr('app.browser_agent.attachment_evidence.POLL_DELAYS',(0,0))
    names={'one':'报告.md'}
    raw=AsyncMock(side_effect=[snapshot(),snapshot(),snapshot(),snapshot(['报告.md']),snapshot(['报告.md'])])
    session=NS(session_id='a',cdp_client=NS(send=NS(DOMSnapshot=NS(captureSnapshot=raw))))
    browser=NS(agent_focus_target_id='tab')
    c=AttachmentCheckpoint(names,{'example.org'})
    await c.prepare(NS(backend_node_id=24),session,browser)
    c.selected.update(names);c.attempted.update(names)
    c.blocked=True;c.reason='待核验'
    human=AsyncMock(return_value={'kind':'CHECKPOINT','decision':'completed'})
    assert await recover_draft_evidence(c,browser,human,AsyncMock())
    assert human.await_count==1 and human.call_args.args[1]=='CHECKPOINT'
    assert c.verified==set(names) and c.attempted==set(names)
    assert c.submission=='NOT_DISPATCHED'
    c.mark_outcome_uncertain('未知人工操作')
    assert not await recover_draft_evidence(c,browser,human,AsyncMock())
    assert human.await_count==1

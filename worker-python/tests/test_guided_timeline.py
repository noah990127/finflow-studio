"""Synthetic recordings only. Never open a user's saved draft or website."""
import json
import pytest
from app.manual_recorder.capture_worker import Capture
from app.manual_recorder.context_evidence import source_hash
from app.manual_recorder.program import check_guided_inputs, guided_hashes, import_codegen

URL = "http://127.0.0.1:18111/"
BODY = "report begins here\n\nnew report excerpt"
FILL = f"page.locator('#editor').fill({BODY!r})"
FOCUS = "page.get_by_text('new report excerpt').click()"
SEND = "page.get_by_role('button',name='Send').click()"
CHECK = "page.get_by_text('View receipt').click()"
EDITOR = [{"tag":"div","attrs":{"id":"editor"}}]


def project(*actions, submits=(), manual=(), focus=EDITOR):
    source = "def run(playwright):\n    page.goto(%r)\n" % URL
    source += "".join(f"    {a}\n" for a in actions)
    proof = dict(guided=True,sourceHash=source_hash(source),fields={},editors={},actions=[],
                 manualAfter=[i+3 for i in manual])
    for index,action in enumerate(actions):
        line = index+3
        if action==FILL:
            proof["fields"][str(line)]="body"
            proof["editors"][str(line)]=EDITOR
        elif action.endswith(".click()"):
            item=dict(line=line,action="click",before=[dict(chain=EDITOR)])
            if index in submits:item["submit"]="send"
            if action==FOCUS and focus:item["editor"]=focus
            proof["actions"].append(item)
    return import_codegen(source,URL,"demo",proof,field_hashes=guided_hashes({"body":BODY}))


def test_reserved_position_and_failed_fill(tmp_path):
    cap=Capture(tmp_path)
    cap.actions.append(dict(action="navigate",code=f"    page.goto({URL!r})"))
    slot=cap.begin_fill("body","#editor",BODY,EDITOR)
    cap.actions.append(dict(action="click",code="    "+CHECK))
    cap.flush()
    assert CHECK not in cap.raw.read_text()
    with pytest.raises(ValueError,match="仍在核验"):
        import_codegen(cap.raw.read_text(),URL,"pending",json.loads(cap.sidecar.read_text()))
    cap.end_fill(slot,False)
    assert CHECK in cap.raw.read_text() and "fill(" not in cap.raw.read_text()
    assert cap.writing is None


def test_only_plain_refocus_is_omitted_and_source_line_survives():
    program=project(FILL,FOCUS,FOCUS,SEND,CHECK,submits=(3,))
    assert [s["sourceLine"] for s in program["steps"]]==[2,3,6,7]
    assert program["submitStep"]=="3" and "new report excerpt" not in program["nativeBody"]
    assert "View receipt" in program["nativeBody"]


@pytest.mark.parametrize("actions,opts", [
    ((FOCUS,FILL),{}),
    ((FILL,FOCUS),{"focus":None}),
    ((FILL,FOCUS),{"focus":[{"tag":"div","attrs":{"id":"other"}}]}),
    ((FILL,FOCUS),{"manual":(1,)}),
    ((FILL,FOCUS,"page.locator('#editor').press('ArrowLeft')"),{}),
    (("page.locator('text=new report excerpt').click()",FILL),{}),
    (("page.locator('div').filter(has_text='new report excerpt').click()",FILL),{}),
])
def test_unproven_dependency_never_becomes_a_broken_script(actions,opts):
    with pytest.raises(ValueError,match="点击依赖"):
        project(*actions,**opts)


def test_no_last_click_fallback_or_duplicate_submit():
    program=project(FILL,CHECK)
    assert program["submitStep"] is None
    with pytest.raises(ValueError,match="没有识别到发送按钮"):
        check_guided_inputs(program,{},0,{"recipient":"digest"})
    with pytest.raises(ValueError,match="多个可能的提交"):
        project(FILL,SEND,SEND,submits=(1,2))


def test_exact_later_reference_keeps_native_locator_with_parameter():
    program=project(FILL,f"page.get_by_text({BODY!r}).click()")
    assert "get_by_text(params['field_001'])" in program["nativeBody"]


def test_prior_submit_cannot_stand_in_for_sending_later_content():
    program=project(SEND,FILL,CHECK,submits=(0,))
    with pytest.raises(ValueError,match="早于本轮填写"):
        check_guided_inputs(program,{},0,{"recipient":"digest","body":"digest"})

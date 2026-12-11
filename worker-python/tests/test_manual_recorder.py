import json
import pytest
from app.manual_recorder.program import import_codegen,configure,as_python,canonical_url
from app.manual_recorder.engine import replay

URL="http://127.0.0.1:18111/"
SOURCE=f"""
from playwright.sync_api import Playwright, sync_playwright
def run(playwright: Playwright):
    browser = playwright.chromium.launch(headless=False)
    context = browser.new_context()
    page = context.new_page()
    page.goto({URL!r})
    page.get_by_label("收件人").fill("recorded@example.test")
    page.get_by_label("主题").fill("原主题")
    page.locator("#body").fill("原正文")
    page.locator("#files").set_input_files(["/private/flow.md", "/private/gaps.md", "/private/report.md"])
    page.get_by_role("button", name="发送").click()
    context.close()
    browser.close()
with sync_playwright() as playwright:
    run(playwright)
"""
def test_codegen_import_parameterizes_all_values_and_paths():
    program=import_codegen(SOURCE,URL,"采购交付")
    assert len(program["parameters"])==6
    assert [s["action"] for s in program["steps"]]==["goto","fill","fill","fill","set_input_files","click"]
    text=json.dumps(program,ensure_ascii=False)+as_python(program)
    for value in ("recorded@example.test","原主题","原正文","/private/"):
        assert value not in text
    configured=configure(program,{"field_001":"收件人"},program["steps"][-1]["id"])
    assert configured["hash"]!=program["hash"]
    assert configured["parameters"][0]["label"]=="收件人"
    compile(as_python(configured),"component.py","exec")

def test_refuse_arbitrary_or_cross_origin_or_credential():
    for source in (SOURCE.replace('page.get_by_label("主题").fill("原主题")','page.evaluate("anything")'),
                   SOURCE.replace(URL,"https://another.example/"),
                   SOURCE.replace("收件人","password")):
        with pytest.raises(ValueError):import_codegen(source,URL,"test")
    with pytest.raises(ValueError):configure(import_codegen(SOURCE,URL,"test"),{},"2")

def test_recorded_dynamic_selector_reuses_current_value():
    source=SOURCE.replace('page.get_by_label("主题").fill','page.get_by_text("recorded@example.test").click()\n    page.get_by_label("主题").fill')
    p=import_codegen(source,URL,"test")
    assert "params['field_001']" in p["steps"][2]["targetSource"]
    assert "recorded@example.test" not in as_python(p)

def test_import_uses_no_model_and_preserves_original_input_privacy():
    p=import_codegen(SOURCE,URL,"test")
    assert "model" not in json.dumps(p)
    assert p["submitStep"] is None

def test_api_verify_publish_idempotency_and_export(tmp_path,monkeypatch):
    import time
    from fastapi.testclient import TestClient
    from app.manual_recorder import service
    monkeypatch.setattr(service,"ROOT",tmp_path)
    service.records.clear();service.browsers.clear();service.jobs.clear()
    calls=[]
    async def fake_replay(program,params,files,profile,report,headless=False,review_wait=None,prepare_wait=None):
        calls.append((program["hash"],params,files))
        result={"status":"AWAITING_BUSINESS_REVIEW","submission":"DISPATCHED",
                "completed":len(program["steps"]),"total":len(program["steps"]),"entries":[]}
        report(result)
        if review_wait:await review_wait()
        return result
    monkeypatch.setattr(service,"replay",fake_replay)
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as c:
        created=c.post("/api/lab",json={"title":"采购交付","url":URL}).json()
        id=created["id"];path=f"/api/lab/{id}"
        r=c.post(path+"/import",json={"source":SOURCE}).json()
        assert r["status"]=="DRAFT"
        assert c.post(path+"/publish",json={}).status_code==409
        r=c.post(path+"/configure",json={"labels":{"field_001":"收件人"},"submitStep":r["program"]["steps"][-1]["id"],"confirm":True}).json()
        assert r["status"]=="CONFIGURED"
        upload={f"file_{i+4:03}":(name,name.encode(),"text/markdown") for i,name in enumerate(["flow.md","gaps.md","report.md"])}
        payload={"requestId":"run-1","confirm":"yes","params":json.dumps({"field_001":"new@example.test","field_002":"new subject","field_003":"new body"})}
        assert c.post(path+"/run",data=payload,files=upload).status_code==200
        for _ in range(50):
            r=c.get(path).json()
            if r["status"]=="REVIEW":break
            time.sleep(.02)
        assert r["status"]=="REVIEW"
        assert c.post(path+"/publish",json={}).status_code==409
        assert c.post(path+"/run",data=payload,files=upload).status_code==200
        assert len(calls)==1
        assert c.post(path+"/review",json={"accepted":True}).json()["status"]=="ACCEPTED"
        published=c.post(path+"/publish",json={}).json()
        assert published["status"]=="PUBLISHED"
        py=c.get(path+"/export/py").text
        assert "new@example.test" not in py and "recorded@example.test" not in py
        assert (tmp_path/"components"/(published["program"]["hash"]+".json")).exists()
        assert (tmp_path/"components"/(published["program"]["hash"]+".py")).exists()
        assert c.get(path,headers={"X-Recorder-Token":"wrong"}).status_code==403


def test_record_only_saves_component_against_original_workflow_step(tmp_path,monkeypatch):
    from fastapi.testclient import TestClient
    from app.manual_recorder import service
    monkeypatch.setattr(service,"ROOT",tmp_path)
    service.records.clear();service.browsers.clear();service.jobs.clear()
    calls=[]
    class FakeCodegen:
        process=None
        def __init__(self,folder,url):self.folder=folder;calls.append(("open",url))
        def start(self,record=True):calls.append(("start",record))
        def begin_recording(self):
            calls.append(("begin",))
            (self.folder/"codegen-private.py").write_text(SOURCE)
            return URL
        def stop(self):calls.append(("stop",))
    monkeypatch.setattr(service,"Codegen",FakeCodegen)
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as c:
        created=c.post("/api/lab",json={"title":"通用表单","url":URL,"workflowId":"workflow-1","stepId":"step-2"}).json()
        path="/api/lab/"+created["id"]
        assert c.post(path+"/record",json={}).status_code==409
        assert c.post(path+"/login",json={}).json()["status"]=="LOGIN_OPEN"
        assert not (tmp_path/"drafts"/created["id"]/"codegen-private.py").exists()
        assert c.post(path+"/record",json={}).json()["status"]=="RECORDING"
        r=c.post(path+"/stop",json={}).json()
        assert r["status"]=="DRAFT" and r["runs"]==[] and not r["published"]
        assert r["recording"]["binding"]=={"workflowId":"workflow-1","stepId":"step-2"}
        assert r["recording"]["state"]=="RECORDED" and not r["recording"]["replayVerified"]
        assert calls==[("open",URL),("start",False),("begin",),("stop",)]
        stored=tmp_path/"recordings"/(r["recording"]["componentHash"]+".json")
        assert stored.exists()
        assert c.get(path+"/recording/py").status_code==200
        assert "recorded@example.test" not in c.get(path+"/recording/py").text
        assert c.post(path+"/publish",json={}).status_code==409
        assert c.post("/api/lab",json={"title":"bad","url":URL,"workflowId":"workflow-1"}).status_code==400
    service.records.clear();service.browsers.clear();service.jobs.clear()
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as c:
        r=c.get(path).json()
        assert r["recording"]["componentHash"]==stored.stem

def test_business_url_query_and_hash_route_preserved():
    url="http://127.0.0.1:18111/form?recordId=42&sort=a&sort=b&empty=&filter=%E9%87%87%E8%B4%AD#/detail?tab=files&mode=edit"
    assert canonical_url(url)==url
    program=import_codegen(SOURCE.replace(URL,url),url,"业务表单")
    assert program["entry"]==url
    assert program["steps"][0]["args"]==[url]
    assert repr(url) in as_python(program)
    for bad in ("https://example.test/?access_token=secret","https://example.test/#/callback?id_token=secret",
                "https://example.test/#access_token=secret","https://user:pass@example.test/"):
        with pytest.raises(ValueError):canonical_url(bad)

def test_raw_capture_survives_conversion_failure_restart_and_reprocessing(tmp_path,monkeypatch):
    import hashlib,stat
    from fastapi.testclient import TestClient
    from app.manual_recorder import service
    from app.manual_recorder.engine import Codegen
    monkeypatch.setattr(service,"ROOT",tmp_path)
    service.records.clear();service.browsers.clear();service.jobs.clear()
    raw=SOURCE.replace('page.get_by_label("主题").fill("原主题")','page.evaluate("not allowed")')
    # Raw script is saved even when a capability check denies execution.
    def fake_start(self,record=True):pass
    def fake_begin(self):self.raw.write_bytes(raw.encode());return URL
    monkeypatch.setattr(Codegen,"start",fake_start)
    monkeypatch.setattr(Codegen,"begin_recording",fake_begin)
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as c:
        created=c.post("/api/lab",json={"title":"通用操作","url":URL,"workflowId":"w","stepId":"s"}).json()
        api="/api/lab/"+created["id"]
        assert c.post(api+"/login",json={}).json()["status"]=="LOGIN_OPEN"
        assert c.post(api+"/record",json={}).json()["status"]=="RECORDING"
        r=c.post(api+"/stop",json={}).json()
        assert r["status"]=="CAPTURED" and r["capture"]["state"]=="NEEDS_ADAPTATION"
        assert "evaluate" in r["error"] and "行" in r["error"]
        assert r["program"] is None and not r["recording"] and r["runs"]==[]
        assert r["rawComponent"]["state"]=="RECORDED"
        assert r["capture"]["binding"]=={"workflowId":"w","stepId":"s"}
        saved=tmp_path/"drafts"/r["id"]/"private-captures"/r["capture"]["id"]/"codegen.py"
        assert saved.read_bytes()==raw.encode()
        assert stat.S_IMODE(saved.stat().st_mode)==0o600
        assert r["capture"]["sha256"]==hashlib.sha256(raw.encode()).hexdigest()
        assert not (saved.parent.parent.parent/"codegen-private.py").exists()
        assert "recorded@example.test" not in json.dumps(r)
        assert c.get(api+"/recording/py").status_code==409
        assert c.post(api+"/publish",json={}).status_code==409
        assert c.post(api+"/adapt",json={}).json()["status"]=="CAPTURED"
        assert saved.read_bytes()==raw.encode()
    service.records.clear();service.browsers.clear();service.jobs.clear()
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as c:
        r=c.get(api).json()
        assert r["capture"]["state"]=="NEEDS_ADAPTATION"
        assert saved.read_bytes()==raw.encode()
        # A future converter update can use the exact retained original.
        def newer_converter(source,url,title):
            assert source==raw
            return import_codegen(SOURCE,url,title)
        monkeypatch.setattr(service,"import_codegen",newer_converter)
        r=c.post(api+"/adapt",json={}).json()
        assert r["status"]=="DRAFT" and r["capture"]["state"]=="ADAPTED"
        assert r["recording"]["replayVerified"] is False and len(r["runs"])==0
        assert saved.read_bytes()==raw.encode()

def test_interrupted_recording_preserves_partial_source_without_replay(tmp_path,monkeypatch):
    from fastapi.testclient import TestClient
    from app.manual_recorder import service
    monkeypatch.setattr(service,"ROOT",tmp_path)
    service.records.clear();service.browsers.clear();service.jobs.clear()
    r={"id":"interrupted","title":"中断","url":URL,"status":"RECORDING","runs":[],"published":[],"program":None}
    service.save(r)
    (service.folder(r)/"codegen-private.py").write_text(SOURCE)
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as c:
        recovered=c.get("/api/lab/interrupted").json()
        assert recovered["status"]=="CAPTURED" and recovered["capture"]["state"]=="PARTIAL"
        assert recovered["capture"]["interrupted"] and recovered["program"] is None
        assert service.capture_path(recovered,recovered["capture"]).read_text()==SOURCE
        assert c.post("/api/lab/interrupted/adapt",json={}).json()["capture"]["state"]=="PARTIAL"
        assert c.get("/api/lab/interrupted/recording/py").status_code==409

def test_standard_codegen_regex_locators_are_data_not_code():
    import re
    from app.manual_recorder.program import resolve
    source=SOURCE.replace('page.get_by_role("button", name="发送").click()', 'page.locator("button").filter(has_text=re.compile(r"^发送$", re.I | re.M)).first.click()')
    p=import_codegen(source,URL,"regex")
    assert "re.compile" in p["nativeBody"] and "re.I | re.M" in p["nativeBody"]
    py=as_python(p)
    assert "re.compile(" in py
    compile(py,"component.py","exec")
    for bad in ['re.compile(some_function())','re.compile("发送", os.system("not executed"))','unknown.compile("发送")']:
        with pytest.raises(ValueError):import_codegen(source.replace('re.compile(r"^发送$", re.I | re.M)',bad),URL,"invalid")

def test_resource_policy_allows_normal_static_dependencies_but_not_cross_site_actions():
    from app.manual_recorder.engine import request_allowed
    from app.manual_recorder.program import origin
    scope=origin("https://business.example.test/home")
    for typ in ("script","stylesheet","font","image","media"):
        assert request_allowed(scope,"https://cdn.example.test/a","GET",typ)
    assert request_allowed(scope,"https://business.example.test/api","POST","xhr")
    assert not request_allowed(scope,"https://external.example.test/api","POST","xhr")
    assert request_allowed(scope,"https://external.example.test/api","GET","fetch")
    assert request_allowed(scope,"https://external.example.test/api","GET","xhr")
    assert request_allowed(scope,"https://auth.example.test/embedded","GET","document",True,False)
    assert not request_allowed(scope,"https://auth.example.test/embedded","POST","document",True,False)
    assert not request_allowed(scope,"https://external.example.test/doc","GET","document",True)
    assert not request_allowed(scope,"https://external.example.test/a","GET","script",True)
    assert not request_allowed(scope,"https://external.example.test/a","POST","script")
    assert not request_allowed(scope,"http://external.example.test/a","GET","script")

def test_context_evidence_is_bound_to_source_and_unique_ancestry():
    from app.manual_recorder.context_evidence import source_hash,matches_context,normalize_state,candidate_chain
    snippet=f"def run(playwright):\n    page.goto({URL!r})\n    page.get_by_text('Shared', exact=True).nth(1).dblclick()\n"
    raw={"chain":[{"tag":"span","attrs":{}},{"tag":"section","attrs":{"id":"intended"}}],"connected":True}
    state=normalize_state(raw)
    other=normalize_state({"chain":[{"tag":"span","attrs":{}},{"tag":"section","attrs":{"id":"other"}}]})
    manifest={"sourceHash":source_hash(snippet),"actions":[{"line":3,"action":"dblclick","before":[state],"after":[other]}]}
    prog=import_codegen(snippet,URL,"context",manifest)
    step=prog["steps"][-1]
    assert step["contextEvidence"]["observedChange"]=="CHANGED"
    assert matches_context(step["contextEvidence"]["before"],state)
    assert not matches_context(step["contextEvidence"]["before"],other)
    assert ".nth(1)" in step["targetSource"]
    assert "await step.target(" in as_python(prog) and ".nth(1)" in as_python(prog)
    compile(as_python(prog),"component.py","exec")
    stale=import_codegen(snippet+"\n",URL,"stale",manifest)
    assert "contextEvidence" not in stale["steps"][-1]

def test_archive_context_sidecar_with_original_script(tmp_path,monkeypatch):
    from app.manual_recorder import service
    from app.manual_recorder.context_evidence import normalize_state,source_hash
    monkeypatch.setattr(service,"ROOT",tmp_path)
    source=f"def run(playwright):\n    page.goto({URL!r})\n    page.get_by_text('Shared').dblclick()\n"
    r={"id":"proof","title":"Proof","url":URL,"status":"RECORDING","runs":[],"published":[]}
    service.save(r)
    state=normalize_state({"chain":[{"tag":"span","attrs":{"id":"target"}}]})
    manifest={"sourceHash":source_hash(source),"actions":[{"line":3,"action":"dblclick","before":[state],"after":[state]}]}
    folder=service.folder(r)
    (folder/"codegen-private.py").write_text(source)
    (folder/"context-private.json").write_text(json.dumps(manifest))
    capture=service.archive_staging(r)
    assert capture["contextCount"]==1 and capture["contextHash"]
    assert (service.capture_path(r,capture).parent/"context.json").exists()
    assert not (folder/"context-private.json").exists()
    service.adapt_capture(r)
    assert r["status"]=="DRAFT"
    assert r["program"]["steps"][-1]["contextEvidence"]["observedChange"]=="NO_OBSERVED_CHANGE"

def test_standard_codegen_text_editing_shortcuts():
    from app.manual_recorder.program import supported_key
    for key in ("ControlOrMeta+a","Meta+a","Control+a","Shift+ArrowLeft","ControlOrMeta+Shift+ArrowRight"):
        assert supported_key(key)
    for key in ("ControlOrMeta+p","Meta+Enter","Control+v","Alt+ArrowLeft","Control+Meta+a"):
        assert not supported_key(key)
    source=SOURCE.replace('page.locator("#body").fill("原正文")','page.locator("#body").fill("原正文")\n    page.locator("#body").press("ControlOrMeta+a")\n    page.locator("#body").fill("替换正文")')
    p=import_codegen(source,URL,"编辑")
    assert next(s for s in p["steps"] if s["action"]=="press")["args"]==["ControlOrMeta+a"]

def test_context_depth_distinguishes_clicked_node_and_its_ancestors():
    from app.manual_recorder.context_evidence import context_depth,normalize_state
    child=normalize_state({"chain":[{"tag":"div","attrs":{"class":"target"}},{"tag":"div","attrs":{"class":"container"}}]})
    ancestor=normalize_state({"chain":[{"tag":"div","attrs":{"class":"container"}}]})
    assert context_depth([child,ancestor],child)==0
    assert context_depth([child,ancestor],ancestor)==1

def test_context_match_retries_transient_document_replacement():
    import asyncio
    from playwright.async_api import Error
    from app.manual_recorder.context_evidence import normalize_state
    from app.manual_recorder.engine import resolve_recorded_control
    raw={"chain":[{"tag":"div","attrs":{"id":"target"}}]}
    class Handle:
        async def evaluate(self,*args):return raw
        async def dispose(self):pass
    handle=Handle()
    class Locator:
        calls=0
        async def element_handles(self):
            self.calls+=1
            if self.calls==1:raise Error("Execution context was destroyed, most likely because of a navigation")
            return [handle]
    loc=Locator();receipt={}
    found=asyncio.run(resolve_recorded_control(loc,{"contextEvidence":{"before":[normalize_state(raw)]}},receipt,timeout=1000))
    assert found is handle and loc.calls==2 and receipt["contextResolution"]=="RECORDED_CONTEXT"

def test_native_source_keeps_locator_and_does_not_interpret_opcodes():
    from app.manual_recorder.program import compile_native,native_source
    source=SOURCE.replace('page.get_by_role("button", name="发送").click()', 'page.get_by_role("button", name="发送").first.click()')
    p=import_codegen(source,URL,"Native")
    assert p["version"]==3 and p["nativeSource"]==native_source(p)
    assert '.first)' in p["nativeSource"] and "await target.click()" in p["nativeSource"]
    assert "recorded@example.test" not in p["nativeSource"] and "getattr" not in p["nativeSource"]
    assert callable(compile_native(p))
    tampered=dict(p,nativeSource=p["nativeSource"]+"# altered")
    with pytest.raises(ValueError):compile_native(tampered)
    # The existing v1 recordings also compile through native calls without
    # requiring users to re-record or changing their original hash.
    legacy={"version":1,"steps":[{"id":"1","action":"goto","target":[],"args":[URL],"kwargs":{}},
            {"id":"2","action":"click","target":[{"method":"get_by_text","args":["Go"],"kwargs":{}}],"args":[],"kwargs":{}}]}
    assert callable(compile_native(legacy))

def test_relaxed_match_tolerates_class_change_with_distinct_anchors():
    from app.manual_recorder.context_evidence import normalize_state,relaxed_context_depth
    old=normalize_state({"chain":[{"tag":"span","attrs":{"class":"focus"}},{"tag":"div","attrs":{"class":"row"}},{"tag":"section","attrs":{"id":"choices"}}]})
    live=normalize_state({"chain":[{"tag":"span","attrs":{"class":"blur"}},{"tag":"div","attrs":{"class":"row"}},{"tag":"section","attrs":{"id":"choices"}}]})
    other=normalize_state({"chain":[{"tag":"span","attrs":{"class":"blur"}},{"tag":"div","attrs":{"class":"row"}},{"tag":"section","attrs":{"id":"selected"}}]})
    assert relaxed_context_depth([old],live)==0
    assert relaxed_context_depth([old],other) is None

def test_native_interface_discovery_supports_iframe_nested_filter_and_options():
    from app.manual_recorder.program import compile_native,import_codegen
    source=f"""def run(playwright):
    page.goto({URL!r}, wait_until="domcontentloaded")
    page.locator("#frame").content_frame.get_by_label("选择").check()
    page.get_by_role("listitem").filter(has=page.get_by_text("订单")).get_by_role("button").click(position={{"x": 2, "y": 3}})
    page.get_by_role("textbox").press("ControlOrMeta+c")
    page.frame_locator("#frame").get_by_label("正文").fill("original body")
"""
    p=import_codegen(source,URL,"native frame")
    assert ".content_frame.get_by_label(" in p["nativeBody"]
    assert ".filter(has=page.get_by_text(" in p["nativeBody"]
    assert "position={'x': 2, 'y': 3}" in p["nativeBody"]
    assert "ControlOrMeta+c" in p["nativeBody"] and "original body" not in p["nativeBody"]
    assert callable(compile_native(p))

def test_native_capability_gate_rejects_arbitrary_code_and_unrecorded_data():
    from app.manual_recorder.program import import_codegen,compile_native
    for action in ("page.evaluate('1')","page.context.close()","page.locator('x').evaluate('1')",
                   "page.locator('x').click(force=True)","page.locator('x').press('ControlOrMeta+v')",
                   "page.locator('x').filter(has=__import__('os')).click()"):
        with pytest.raises(ValueError):import_codegen(f"def run(playwright):\n    page.goto({URL!r})\n    {action}\n",URL,"unsafe")
    p=import_codegen(SOURCE,URL,"test")
    p["nativeBody"]=p["nativeBody"].replace("page.goto(","page.evaluate(",1)
    with pytest.raises(ValueError):compile_native(p)

def test_legacy_login_prefix_is_excluded_only_at_recorded_business_navigation():
    from app.manual_recorder.program import import_codegen
    src=f"""def run(playwright):
    page.goto({URL!r})
    page.get_by_label("Account").fill("login account")
    page.get_by_role("button",name="Login").click()
    page.goto({(URL+"business")!r})
    page.get_by_label("Body").fill("recorded business")
    page.get_by_role("button",name="Submit").click()
"""
    p=import_codegen(src,URL,"business",business_start_line=5)
    assert p["businessStartLine"]==5 and p["entry"]==URL+"business"
    assert len(p["steps"])==3 and len(p["parameters"])==1
    assert "Login" not in p["nativeBody"] and "login account" not in p["nativeBody"]
    with pytest.raises(ValueError):import_codegen(src,URL,"invalid",business_start_line=3)

def test_studio_restore_pinned_native_component_without_replaying(tmp_path,monkeypatch):
    from fastapi.testclient import TestClient
    from app.manual_recorder import service
    monkeypatch.setattr(service,"ROOT",tmp_path)
    service.records.clear();service.browsers.clear();service.jobs.clear()
    p=import_codegen(SOURCE,URL,"Studio component")
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as c:
        payload={"workflowId":"studio-session","stepId":"mail","program":p}
        response=c.post("/api/lab/restore-component",json=payload)
        assert response.status_code==200,response.text
        r=response.json()
        assert r["binding"]=={"workflowId":"studio-session","stepId":"mail"}
        assert r["status"]=="DRAFT" and r["runs"]==[] and r["program"]["hash"]==p["hash"]
        assert c.post("/api/lab/restore-component",json=payload).json()["id"]==r["id"]
        invalid=dict(p,nativeBody=p["nativeBody"]+"\npage.evaluate('not allowed')")
        assert c.post("/api/lab/restore-component",json={**payload,"program":invalid}).status_code==400


def test_guided_workflow_refresh_and_replay_are_separate_from_demonstration(tmp_path, monkeypatch):
    from fastapi.testclient import TestClient
    from uuid import uuid4
    from app.manual_recorder import service
    monkeypatch.setattr(service, "ROOT", tmp_path)
    monkeypatch.setattr(service, "records", {})
    with TestClient(service.app, base_url="http://127.0.0.1", headers={"X-Recorder-Token":service.TOKEN}) as c:
        endpoint = "/api/lab/guided"
        first = dict(taskId=str(uuid4()), workflowId="work", stepId="delivery", title="模拟交付", url=URL)
        initial = c.post(endpoint, json=first).json()
        assert initial["status"] == "NEW" and initial["runs"] == []
        assert c.post(endpoint, json=first).json()["id"] == initial["id"]
        assert c.post(endpoint, json=dict(first,stepId="other")).status_code == 409
        program = import_codegen(SOURCE, URL, "模拟交付")
        again = dict(first, taskId=str(uuid4()), program=program)
        assert c.post(endpoint, json=dict(again,url="https://other.invalid/")).status_code == 400
        restored = c.post(endpoint, json=again).json()
        assert restored["status"] == "CONFIGURED" and restored["runs"] == []
        assert restored["program"]["hash"] == program["hash"]
        service.records[restored["id"]]["status"] = "REVIEW"
        assert c.post(endpoint,json=again).json()["status"] == "REVIEW"
        assert c.post(endpoint,json=dict(again,taskId=str(uuid4()))).status_code == 409


def test_guided_authorized_files_and_body_are_bound_to_current_task(tmp_path, monkeypatch):
    import base64
    import hashlib
    from uuid import uuid4
    from fastapi.testclient import TestClient
    from app.manual_recorder import service
    from app.manual_recorder.context_evidence import source_hash

    monkeypatch.setattr(service,"ROOT",tmp_path)
    monkeypatch.setattr(service,"records",{})
    monkeypatch.setattr(service,"browsers",{})
    class Browser:
        process=None
        def begin_recording(self):
            batch=json.loads((folder/"guided-files.json").read_text())
            assert [base64.b64decode(f["buffer"]) for f in batch]==[b"current"]
            return URL
        def stop(self):pass
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as client:
        task=str(uuid4())
        item=client.post("/api/lab/guided",json=dict(taskId=task,workflowId="w",stepId="s",title="交付",url=URL)).json()
        rid=item["id"]
        path="/api/lab/"+rid
        rec=service.records[rid]
        folder=service.folder(rec)
        service.browsers[rid]=Browser()
        def start(key,name="result.md"):
            return client.post(path+"/guided-record",data={"taskId":key,"fields":json.dumps({"body":"原正文"})},
                               files={"files":(name,b"current")})
        assert start(task).status_code==409
        rec["status"]="LOGIN_OPEN"
        assert start(str(uuid4())).status_code==409
        assert start(task,"../bad").status_code==400
        result=start(task)
        assert result.status_code==200,result.text
        assert start(task).status_code==409
        assert "fieldHashes" not in result.json() and not (folder/"guided-files.json").exists()
        assert rec["fieldHashes"]["body"]==hashlib.sha256("原正文".encode()).hexdigest()
        raw=SOURCE.replace('set_input_files(["/private/flow.md", "/private/gaps.md", "/private/report.md"])',
                           'fill('+repr("C:\\fakepath\\result.md")+')')
        line=next(i for i,s in enumerate(raw.splitlines(),1) if "fakepath" in s)
        manifest={"sourceHash":source_hash(raw),"actions":[{"line":line,"action":"set_input_files","files":["result.md"]}]}
        with pytest.raises(ValueError,match="附件缺少选择记录"):
            import_codegen(raw,URL,"无凭证")
        (folder/"codegen-private.py").write_text(raw)
        (folder/"context-private.json").write_text(json.dumps(manifest))
        out=client.post(path+"/stop").json()
        assert out["status"]=="DRAFT",out.get("error")
        assert out["program"]["parameters"][2]["workflowField"]=="body"
        assert "set_input_files" in out["python"] and "fakepath" not in out["python"]
        rec["expectedFileCount"]=2
        service.adapt_capture(rec)
        assert rec["status"]=="CAPTURED" and "未完整记录" in rec["error"]


def test_image_cache_uses_request_url_within_owning_document():
    from app.manual_recorder.downloads import cached_image_resource

    document = "https://example.test/mail?account=1"
    image = "https://cdn.example.test/image?id=2"
    target = {"url": image + "#detail", "doc": document + "#/message/3", "mainFrame": True}
    resources = [{"type":"Image", "url":image}, {"type":"Image", "url":image.replace("id=2", "id=20")}]
    child = {"frame":{"id":"child", "url":document}, "resources":resources}
    tree = {"frame":{"id":"main", "url":document}, "resources":resources, "childFrames":[child]}
    assert cached_image_resource(tree, target) == {"frameId":"main", "url":image}
    assert cached_image_resource(tree, {**target, "mainFrame":False}) == {"frameId":"child", "url":image}
    with pytest.raises(ValueError, match="所在的页面"):
        cached_image_resource(tree, {**target, "doc":document.replace("account=1", "account=2")})
    with pytest.raises(ValueError, match="原始图片资源"):
        cached_image_resource(tree, {**target, "url":image.replace("id=2", "id=3")})

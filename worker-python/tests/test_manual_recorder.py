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
    assert p["steps"][2]["target"][0]["args"]==[{"param":"field_001"}]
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
    async def fake_replay(program,params,files,profile,report,headless=False,review_wait=None):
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
        assert c.get(path,headers={"X-Recorder-Token":"wrong"}).status_code==403


def test_record_only_saves_component_against_original_workflow_step(tmp_path,monkeypatch):
    from fastapi.testclient import TestClient
    from app.manual_recorder import service
    monkeypatch.setattr(service,"ROOT",tmp_path)
    service.records.clear();service.browsers.clear();service.jobs.clear()
    calls=[]
    class FakeCodegen:
        process=None
        def __init__(self,folder,url):calls.append(("open",url))
        def start(self,record=True):calls.append(("start",record))
        def stop(self):calls.append(("stop",))
        def take_source(self):return SOURCE
    monkeypatch.setattr(service,"Codegen",FakeCodegen)
    with TestClient(service.app,base_url="http://127.0.0.1",headers={"X-Recorder-Token":service.TOKEN}) as c:
        created=c.post("/api/lab",json={"title":"通用表单","url":URL,"workflowId":"workflow-1","stepId":"step-2"}).json()
        path="/api/lab/"+created["id"]
        assert c.post(path+"/record",json={}).json()["status"]=="RECORDING"
        r=c.post(path+"/stop",json={}).json()
        assert r["status"]=="DRAFT" and r["runs"]==[] and not r["published"]
        assert r["recording"]["binding"]=={"workflowId":"workflow-1","stepId":"step-2"}
        assert r["recording"]["state"]=="RECORDED" and not r["recording"]["replayVerified"]
        assert calls==[("open",URL),("start",True),("stop",)]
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

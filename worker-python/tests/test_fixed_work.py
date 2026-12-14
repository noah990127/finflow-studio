import asyncio
import pytest
from app.config import settings
from app.fixed_work import FixedModelRequest, model_snapshot, execute_model
from app.llm import llm

@pytest.fixture(autouse=True)
def fixed_api_fixture(monkeypatch):
    monkeypatch.setattr(settings,"fixed_model_provider","deepseek")
    monkeypatch.setattr(settings,"deepseek_api_key","fixture")


def test_pinned_model_rejects_configuration_drift(monkeypatch):
    monkeypatch.setattr(settings, 'llm_provider', 'deepseek')
    snapshot = model_snapshot()
    monkeypatch.setattr(settings, 'deepseek_chat_model', 'different-model')
    with pytest.raises(ValueError, match='配置已变化'):
        asyncio.run(execute_model(FixedModelRequest(snapshot=snapshot, prompt='固定提示词', inputs={'a': 'text'})))


def test_fixed_prompt_keeps_instruction_and_replaces_only_input(monkeypatch):
    monkeypatch.setattr(settings, 'llm_provider', 'deepseek')
    calls = []
    async def complete(provider, configuration, system, user, **kwargs):
        calls.append((system, user))
        return 'result'
    monkeypatch.setattr("app.fixed_work.complete_api_text", complete)
    snapshot = model_snapshot()
    for data in ['old', 'new', 'new']:
        result = asyncio.run(execute_model(FixedModelRequest(snapshot=snapshot, prompt='fixed system', inputs={'source': data})))
        assert result['content'] == 'result'
    assert all(call[0] == 'fixed system' for call in calls)
    assert calls[1] == calls[2]
    assert snapshot['tools'] == []


def test_coordinator_cli_is_not_fixed_inference_provider(monkeypatch):
    monkeypatch.setattr(settings,"llm_provider","codex-cli")
    monkeypatch.setattr(settings,"fixed_model_provider","deepseek")
    monkeypatch.setattr(settings,"deepseek_api_key","fixture")
    snapshot=model_snapshot()
    assert snapshot["provider"]=="deepseek"
    assert snapshot["executor"]=="direct-api-v2"
    assert snapshot["tools"]==[]
    async def forbidden(*args,**kwargs):
        raise AssertionError("fixed executor must never launch Agent CLI")
    monkeypatch.setattr(llm,"_complete_codex_cli",forbidden)
    with pytest.raises(ValueError,match="旧版固定工序"):
        asyncio.run(execute_model(FixedModelRequest(snapshot={"provider":"codex-cli"},prompt="old")))
    monkeypatch.setattr(settings,"deepseek_api_key","")
    with pytest.raises(ValueError,match="凭证未配置"):model_snapshot()


def test_empty_output_fails_without_fallback(monkeypatch):
    monkeypatch.setattr(settings, 'llm_provider', 'deepseek')
    async def empty(*args, **kwargs):
        return ''
    monkeypatch.setattr("app.fixed_work.complete_api_text", empty)
    with pytest.raises(ValueError, match='未返回文本'):
        asyncio.run(execute_model(FixedModelRequest(snapshot=model_snapshot(), prompt='fixed', inputs={'a': 'b'})))


def test_same_sql_recomputes_changed_and_unchanged_data_through_http():
    import json
    from fastapi.testclient import TestClient
    from app.main import app
    client = TestClient(app)
    sql = 'select sum(amount) as total from source'
    def run(content):
        return client.post('/v1/data-transforms/sample', files=[('files', ('data.csv', content, 'text/csv'))],
                           data={'metadata': json.dumps([{'alias': 'source', 'name': 'data.csv', 'source_kind': 'FILE'}]), 'script': sql})
    assert run(b'amount\n10\n20\n').json()['rows'] == [{'total': 30}]
    assert run(b'amount\n10\n40\n').json()['rows'] == [{'total': 50}]
    assert run(b'amount\n10\n40\n').json()['rows'] == [{'total': 50}]
    assert run(b'wrong_column\n10\n').status_code >= 400

def test_fixed_model_runtime_failure_returns_actionable_safe_error(monkeypatch):
    from fastapi.testclient import TestClient
    from app.api.app import app
    async def unavailable(*args):
        raise RuntimeError("Codex CLI exceeded retry limit 429 Too Many Requests sk-private")
    monkeypatch.setattr("app.api.app.execute_model", unavailable)
    with TestClient(app) as client:
        response = client.post("/v1/fixed-work/model-execute", json={"prompt":"test","snapshot":{}})
    assert response.status_code == 503
    assert "429" in response.json()["detail"]
    assert "sk-private" not in response.text


def test_stalled_inference_is_not_retried(monkeypatch):
    from app.llm import CodexCliTimeout
    monkeypatch.setattr(settings,"fixed_model_provider","deepseek")
    monkeypatch.setattr(settings,"deepseek_api_key","fixture")
    for kind in ["first_token","idle","total"]:
        calls=[]
        async def stall(*args,**kwargs):
            calls.append(1)
            raise CodexCliTimeout("生成超时",kind=kind)
        monkeypatch.setattr("app.fixed_work.complete_api_text",stall)
        with pytest.raises(CodexCliTimeout):
            asyncio.run(execute_model(FixedModelRequest(snapshot=model_snapshot(),prompt="fixed")))
        assert len(calls)==1


def test_started_inference_transport_failure_does_not_restart(monkeypatch):
    from app.fixed_text_api import TransientInferenceError
    calls=[]
    async def disconnected(*args,**kwargs):
        calls.append(1)
        kwargs["on_progress"]({"phase":"generating"})
        raise TransientInferenceError("connection interrupted")
    monkeypatch.setattr("app.fixed_work.complete_api_text",disconnected)
    with pytest.raises(TransientInferenceError):
        asyncio.run(execute_model(FixedModelRequest(snapshot=model_snapshot(),prompt="fixed")))
    assert len(calls)==1


def test_heartbeat_stream_cannot_extend_first_token_budget(monkeypatch):
    import httpx
    from app.fixed_text_api import complete_api_text
    from app.llm import CodexCliTimeout
    original=httpx.AsyncClient
    class Heartbeats(httpx.AsyncByteStream):
        async def __aiter__(self):
            for _ in range(100):
                yield b": keepalive\n\n"
                await asyncio.sleep(.025)
    def handler(request):
        return httpx.Response(200,stream=Heartbeats())
    monkeypatch.setattr("app.fixed_text_api.httpx.AsyncClient",lambda **kwargs:original(transport=httpx.MockTransport(handler),**kwargs))
    with pytest.raises(CodexCliTimeout) as exc:
        asyncio.run(complete_api_text("deepseek",None,"fixed","demo",first_token_seconds=.15,idle_seconds=.5,total_seconds=2,on_progress=lambda _:None))
    assert exc.value.kind=="first_token"


def test_old_large_timeout_values_are_capped(monkeypatch):
    from app.fixed_work import execution_budget
    monkeypatch.setattr(settings,"fixed_model_first_token_seconds",420)
    monkeypatch.setattr(settings,"fixed_model_idle_seconds",420)
    monkeypatch.setattr(settings,"fixed_model_total_seconds",1200)
    assert execution_budget()==(60,90,300)


def test_fixed_stream_never_exposes_partial_text_and_requires_complete(monkeypatch):
    import json
    from fastapi.testclient import TestClient
    from app.api.app import app
    async def execute(body, progress):
        progress({"type":"progress","phase":"reasoning","attempt":1,"elapsedSeconds":1})
        return {"content":"完整结果", "modelSnapshot":{}}
    monkeypatch.setattr("app.api.app.execute_model", execute)
    with TestClient(app) as client:
        response = client.post("/v1/fixed-work/model-execute-stream", json={"prompt":"test","snapshot":{}})
        events = [json.loads(line) for line in response.text.splitlines()]
    assert [e["type"] for e in events] == ["progress", "complete"]
    assert events[-1]["content"] == "完整结果"


@pytest.mark.parametrize("provider,events", [
    ("deepseek", [{"choices":[{"delta":{"reasoning_content":"private analysis"},"finish_reason":None}]},
                  {"choices":[{"delta":{"content":"report"},"finish_reason":None}]},
                  {"choices":[{"delta":{},"finish_reason":"stop"}]}]),
    ("codex", [{"type":"response.reasoning_summary_text.delta","delta":"private analysis"},
               {"type":"response.output_text.delta","delta":"report"},
               {"type":"response.completed","response":{"output_text":"report"}}])
])
def test_api_stream_requires_terminal_event_and_emits_only_metadata(monkeypatch, provider, events):
    import httpx, json
    from app.fixed_text_api import TransientInferenceError, complete_api_text
    original = httpx.AsyncClient
    monkeypatch.setattr(settings, "openai_api_key", "fixture")
    monkeypatch.setattr(settings, "deepseek_api_key", "fixture")
    for complete in [True, False]:
        recorded = []
        selected = events if complete else events[:-1]
        def handler(request):
            assert json.loads(request.content)["stream"] is True
            body = ''.join('data: ' + json.dumps(e) + '\n\n' for e in selected)
            return httpx.Response(200, content=body, headers={"content-type":"text/event-stream"})
        monkeypatch.setattr("app.fixed_text_api.httpx.AsyncClient", lambda **kwargs: original(transport=httpx.MockTransport(handler), **kwargs))
        call = complete_api_text(provider, None, "fixed", "sample", idle_seconds=2, total_seconds=5, on_progress=recorded.append)
        if complete:
            assert asyncio.run(call) == "report"
            assert "reasoning" in [e["phase"] for e in recorded]
            assert all("text" not in e and "private" not in str(e) for e in recorded)
        else:
            with pytest.raises(TransientInferenceError, match="未返回完整成果"):
                asyncio.run(call)


def test_connection_error_retries_once_but_rate_limit_does_not(monkeypatch):
    from app.fixed_text_api import TransientInferenceError
    monkeypatch.setattr(settings, 'llm_provider', 'deepseek')
    for error, expected in [(TransientInferenceError("连接中断"),2),(RuntimeError("429"),1)]:
        calls=[]
        async def fake(*args, **kwargs):
            calls.append(1)
            if len(calls)==1:
                raise error
            return "recovered"
        monkeypatch.setattr("app.fixed_work.complete_api_text",fake)
        request=FixedModelRequest(snapshot=model_snapshot(),prompt="fixed")
        if expected==2:
            assert asyncio.run(execute_model(request))["content"]=="recovered"
        else:
            with pytest.raises(RuntimeError,match="429"):
                asyncio.run(execute_model(request))
        assert len(calls)==expected


def test_new_report_snapshots_pin_non_thinking_without_invalidating_old_versions(monkeypatch):
    monkeypatch.setattr(settings,'fixed_model_thinking','disabled')
    new=model_snapshot()
    old=model_snapshot(thinking=None)
    assert new['thinking']=='disabled' and 'thinking' not in old and new['hash']!=old['hash']
    calls=[]
    async def complete(*args,**kwargs):
        calls.append(kwargs['thinking']);return 'report'
    monkeypatch.setattr('app.fixed_work.complete_api_text',complete)
    for snap in (new,old):
        assert asyncio.run(execute_model(FixedModelRequest(snapshot=snap,prompt='fixture')))['content']=='report'
    assert calls==['disabled',None]


@pytest.mark.parametrize('reason,expected_category,expected_text',[
    ('length','output_limit','推理耗尽预算'),
    ('insufficient_system_resource','provider_interrupted','中途停止'),
    ('aborted','provider_interrupted','中途停止'),
])
def test_fixed_stream_terminal_errors_preserve_reason_not_cli_message(monkeypatch,reason,expected_category,expected_text):
    import httpx,json
    from app.fixed_text_api import complete_api_text,FixedInferenceError,fixed_failure
    original=httpx.AsyncClient
    events=[{'choices':[{'delta':{'reasoning_content':'private reasoning'},'finish_reason':None}]},
            {'choices':[{'delta':{},'finish_reason':reason}]}]
    def handler(req):
        payload=json.loads(req.content)
        assert payload['thinking']=={'type':'disabled'}
        return httpx.Response(200,content=''.join('data: '+json.dumps(e)+'\n\n' for e in events))
    monkeypatch.setattr('app.fixed_text_api.httpx.AsyncClient',lambda **kw:original(transport=httpx.MockTransport(handler),**kw))
    with pytest.raises(FixedInferenceError) as exc:
        asyncio.run(complete_api_text('deepseek',None,'fixed','sample',idle_seconds=2,total_seconds=5,on_progress=lambda _:None,thinking='disabled'))
    category,message=fixed_failure(exc.value)
    assert category==expected_category and expected_text in message
    assert 'Codex CLI' not in message and 'private reasoning' not in message


def test_fixed_api_endpoint_error_category_no_cli_and_no_reasoning_text(monkeypatch):
    import json
    from fastapi.testclient import TestClient
    from app.api.app import app
    from app.fixed_text_api import FixedInferenceError
    async def failed(*args):
        raise FixedInferenceError('output_limit','模型输出达到上限，未保存成果')
    monkeypatch.setattr('app.api.app.execute_model',failed)
    with TestClient(app) as client:
        response=client.post('/v1/fixed-work/model-execute-stream',json={'prompt':'fixture'})
    events=[json.loads(line) for line in response.text.splitlines()]
    assert events[-1]=={'type':'error','message':'模型输出达到上限，未保存成果','category':'output_limit'}


@pytest.mark.parametrize("structured,thinking,enabled", [
    (True, "disabled", True), (False, "disabled", False), (True, "high", False),
])
def test_json_output_is_explicit_and_scoped(monkeypatch, structured, thinking, enabled):
    import httpx
    import json
    original = httpx.AsyncClient
    calls = []

    def handler(req):
        calls.append(json.loads(req.content))
        event = {"choices": [{"delta": {"content": '{"facts":[]}'}, "finish_reason": "stop"}]}
        return httpx.Response(200, content="data: " + json.dumps(event) + "\n\ndata: [DONE]\n\n")

    monkeypatch.setattr("app.fixed_text_api.httpx.AsyncClient",
                        lambda **kw: original(transport=httpx.MockTransport(handler), **kw))
    request = FixedModelRequest(snapshot=model_snapshot(thinking=thinking), prompt="Return JSON",
                                jsonOutput=structured)
    result = asyncio.run(execute_model(request))
    assert result["content"] == '{"facts":[]}'
    assert len(calls) == 1
    assert calls[0].get("response_format") == ({"type": "json_object"} if enabled else None)


def test_usage_only_chunk_after_final_text_is_recorded_once(monkeypatch):
    import httpx, json
    from app.fixed_text_api import complete_api_text
    original = httpx.AsyncClient
    monkeypatch.setattr(settings, "deepseek_api_key", "test")
    chunks = [
        {"choices": [{"delta": {"content": "report"}, "finish_reason": "stop"}]},
        {"choices": [], "usage": {"prompt_tokens": 120, "completion_tokens": 30, "prompt_cache_hit_tokens": 80}},
    ]
    def reply(req):
        assert json.loads(req.content)["stream_options"]["include_usage"]
        return httpx.Response(200, text="".join("data: "+json.dumps(c)+"\n\n" for c in chunks))
    monkeypatch.setattr("app.fixed_text_api.httpx.AsyncClient",
                        lambda **kw: original(transport=httpx.MockTransport(reply), **kw))
    events = []
    assert asyncio.run(complete_api_text("deepseek", None, "fixed", "input", idle_seconds=2,
                                         total_seconds=5, on_progress=events.append)) == "report"
    start, = [e for e in events if e["type"] == "model_start"]
    usage, = [e for e in events if e["type"] == "usage"]
    assert start["callId"] == usage["callId"]
    assert (usage["inputTokens"], usage["outputTokens"], usage["cachedInputTokens"]) == (120,30,80)

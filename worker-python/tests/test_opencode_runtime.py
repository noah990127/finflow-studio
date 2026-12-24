import asyncio
import json
from pathlib import Path

import httpx
import pytest

from app.agent.opencode_bridge import GatewayBridge, dispatch
from app.agent.opencode_runtime import cli_config, configured_providers, run_opencode_stream, stop_process, task_prompt
from app.agent.runtime import ContinuousAgentRequest
from app.config import settings


def request():
    return ContinuousAgentRequest(run_id="run-1", session_id="session-1", goal="核对销售，不要生成PPT",
                                  page="project-home", project_id="p1", capabilities=[],
                                  gateway_url="http://java:8080", gateway_token="private-token", timeout_seconds=2)


def test_deepseek_key_required_and_injected_without_mutating_config(monkeypatch):
    monkeypatch.setattr(settings, 'opencode_model', 'deepseek/deepseek-v4-flash')
    monkeypatch.setattr(settings, 'deepseek_api_key', '')
    config = {'provider': {'deepseek': {'options': {'baseURL': 'https://api.deepseek.com/v1'}}}}
    with pytest.raises(RuntimeError, match='DEEPSEEK_API_KEY'):
        configured_providers(config)
    monkeypatch.setattr(settings, 'deepseek_api_key', 'test-key')
    assert configured_providers(config)['deepseek']['options']['apiKey'] == 'test-key'
    assert 'apiKey' not in config['provider']['deepseek']['options']


def test_config_denies_direct_tools_and_uses_only_gateway():
    config = cli_config(Path('/bridge.py'), Path('/gateway.json'))
    assert config['permission'] == {'*': 'deny', 'finflow_*': 'allow'}
    assert config['share'] == 'disabled'
    assert list(config['mcp']) == ['finflow']
    assert 'private-token' not in json.dumps(config)


def test_prompt_keeps_goal_without_keyword_routing_or_gateway_secret():
    prompt = task_prompt(request())
    assert '核对销售，不要生成PPT' in prompt
    assert 'private-token' not in prompt
    assert 'work.update' in prompt
    assert 'business-knowledge-modeling:' in prompt
    assert 'find_skills' in prompt
    assert 'WAITING_INPUT' in prompt
    assert 'My Work is the user-facing workflow' in prompt
    assert 'work.plan_components' in prompt and 'work.run_components' in prompt
    assert 'business stages are read-only explanations' in prompt
    assert 'Before any generation, browser dispatch or business stage update' in prompt
    assert 'Do not create a separate legacy node/edge workflow' in prompt


def test_resource_naming_policy_is_shared_and_preserves_full_goal():
    from app.agent.naming import RESOURCE_NAMING_POLICY
    from app.agent.codex_runtime import task_prompt as codex_prompt
    req = request()
    req.goal = '新建一个项目，调研进口猫咪冻干，价格不重要，质量安全第一'
    for build in (task_prompt, codex_prompt):
        prompt = build(req)
        assert RESOURCE_NAMING_POLICY in prompt
        assert req.goal in prompt
        assert '不要机械截断' in prompt
        assert '严格保留其指定名称' in prompt
        assert '不擅自批量重命名历史资源' in prompt


def test_bridge_preserves_arguments_and_handles_platform_authorization(tmp_path):
    seen = []
    def handler(req):
        seen.append(req)
        return httpx.Response(200, json={'success': False, 'failureType': 'AUTHORIZATION'})
    config = request().model_dump()
    config['capabilities'] = [{'id': 'resource.delete'}]
    pending = tmp_path / 'approval.json'
    with httpx.Client(transport=httpx.MockTransport(handler)) as client:
        bridge = GatewayBridge(config, client, pending)
        args = {'tool': 'resource.delete', 'arguments': {'resource_id': 'f1'}}
        bridge.call('execute', args)
        assert json.loads(seen[0].content) == args
        assert seen[0].headers['X-Agent-Gateway-Token'] == 'private-token'
        assert json.loads(pending.read_text())['arguments'] == args['arguments']
        with pytest.raises(ValueError):
            bridge.call('execute', {'tool': 'shell', 'arguments': {}})
        with pytest.raises(ValueError):
            bridge.call('workflow_status', {'run_id': '../other'})


def test_bridge_mcp_handshake_and_errors(tmp_path):
    with httpx.Client(transport=httpx.MockTransport(lambda r: httpx.Response(503))) as client:
        bridge = GatewayBridge(request().model_dump(), client, tmp_path / 'approval.json')
        assert dispatch(bridge, {'method': 'initialize', 'params': {'protocolVersion': '2025-03-26'}})['protocolVersion'] == '2025-03-26'
        assert {tool['name'] for tool in dispatch(bridge, {'method': 'tools/list'})['tools']} == {'catalog', 'execute', 'workflow_status', 'find_skills'}
        assert dispatch(bridge, {'method': 'tools/call', 'params': {'name': 'execute', 'arguments': {'tool': 'unknown'}}})['isError']


@pytest.mark.asyncio
async def test_missing_cli_fails_without_falling_back(monkeypatch):
    monkeypatch.setattr(settings, 'opencode_cli_path', '/nonexistent/opencode')
    with pytest.raises(RuntimeError, match='未切回旧 Agent'):
        async for _ in run_opencode_stream(request()):
            pass


@pytest.mark.asyncio
async def test_cancellation_reaps_process_group():
    import sys
    process = await asyncio.create_subprocess_exec(sys.executable, '-c', 'import time; time.sleep(60)', start_new_session=True)
    await stop_process(process)
    assert process.returncode is not None


class FakeProcess:
    def __init__(self, lines, code=0):
        self.stdout = asyncio.StreamReader()
        self.stdout.feed_data(lines)
        self.stdout.feed_eof()
        self.returncode = code
    async def communicate(self):
        return await self.stdout.read(), b''
    async def wait(self):
        return self.returncode


@pytest.mark.asyncio
@pytest.mark.parametrize('events,success', [
    ([{'type': 'text', 'part': {'text': '已保存底稿'}}, {'type': 'step_finish', 'part': {'reason': 'stop'}}], True),
    ([{'type': 'text', 'part': {'text': '正在处理'}}], False),
    ([{'type': 'error', 'error': 'secret'}], False),
])
async def test_cli_exit_requires_terminal_event(tmp_path, monkeypatch, events, success):
    config = tmp_path / 'provider.json'; config.write_text('{"provider": {}}')
    monkeypatch.setattr(settings, 'opencode_provider_config', str(config))
    monkeypatch.setattr(settings, 'opencode_model', 'company/model')
    monkeypatch.setattr('app.agent.opencode_runtime.shutil.which', lambda _: '/opencode')
    launched = []
    async def spawn(*args, **kwargs):
        launched.append((args, kwargs))
        if '--version' in args:
            return FakeProcess(b'1.2.0\n')
        return FakeProcess(('\n'.join(json.dumps(e) for e in events) + '\n').encode())
    monkeypatch.setattr(asyncio, 'create_subprocess_exec', spawn)
    if success:
        result = [event async for event in run_opencode_stream(request())]
        assert result[-1]['type'] == 'completed'
        assert result[-1]['content'] == '已保存底稿'
    else:
        with pytest.raises(RuntimeError):
            _ = [event async for event in run_opencode_stream(request())]
    assert launched[-1][1]['start_new_session'] is True
    assert launched[-1][1]['stdin'].closed
    assert request().goal not in str(launched[-1][0])
    assert launched[-1][1]['env']['OPENCODE_DISABLE_DEFAULT_PLUGINS'] == 'true'
    assert 'private-token' not in str(launched[-1][0])
    assert 'OPENAI_API_KEY' not in launched[-1][1]['env']


@pytest.mark.asyncio
async def test_v2_is_rejected_before_starting_model(tmp_path, monkeypatch):
    config = tmp_path / 'provider.json'; config.write_text('{"provider": {}}')
    monkeypatch.setattr(settings, 'opencode_provider_config', str(config))
    monkeypatch.setattr(settings, 'opencode_model', 'company/model')
    monkeypatch.setattr('app.agent.opencode_runtime.shutil.which', lambda _: '/opencode')
    async def spawn(*args, **kwargs):
        assert '--version' in args
        return FakeProcess(b'2.0.0\n')
    monkeypatch.setattr(asyncio, 'create_subprocess_exec', spawn)
    with pytest.raises(RuntimeError, match='v2'):
        _ = [event async for event in run_opencode_stream(request())]


@pytest.mark.asyncio
async def test_timeout_cleans_up_child(tmp_path, monkeypatch):
    config = tmp_path / 'provider.json'; config.write_text('{"provider": {}}')
    monkeypatch.setattr(settings, 'opencode_provider_config', str(config))
    monkeypatch.setattr(settings, 'opencode_model', 'company/model')
    monkeypatch.setattr('app.agent.opencode_runtime.shutil.which', lambda _: '/opencode')
    process = FakeProcess(b'')
    process.stdout = asyncio.StreamReader()
    stopped = []
    async def spawn(*args, **kwargs):
        return FakeProcess(b'1.2.0\n') if '--version' in args else process
    async def stop(child):
        stopped.append(child)
    monkeypatch.setattr(asyncio, 'create_subprocess_exec', spawn)
    monkeypatch.setattr('app.agent.opencode_runtime.stop_process', stop)
    req = request(); req.timeout_seconds = 0
    with pytest.raises(RuntimeError, match='总执行时限'):
        _ = [event async for event in run_opencode_stream(req)]
    assert process in stopped


def test_tacit_chat_uses_scoped_ledger_instructions_on_all_runtimes():
    from app.agent.runtime import AgentCapability, _continuous_instructions
    from app.agent.tacit_instructions import TACIT_INSTRUCTIONS
    req = request()
    req.goal = "只读讨论业务台账"
    req.capabilities = [
        AgentCapability(id="tacit.workspace", title="查看台账", description="查看",
                        mode="READ", risk="READ_ONLY"),
    ]
    for prompt in (task_prompt(req), _continuous_instructions(req)):
        assert TACIT_INSTRUCTIONS in prompt
        assert "work.publish_implementation" not in prompt
        assert "private-token" not in prompt


@pytest.mark.asyncio
async def test_intent_inference_has_no_gateway_or_tools(tmp_path, monkeypatch):
    from app.agent.opencode_runtime import TextInference
    config = tmp_path / "provider.json"
    config.write_text('{"provider": {}}')
    monkeypatch.setattr(settings, "opencode_provider_config", str(config))
    monkeypatch.setattr(settings, "opencode_model", "company/model")
    monkeypatch.setattr("app.agent.opencode_runtime.shutil.which", lambda _: "/opencode")

    async def spawn(*args, **kwargs):
        if "--version" in args:
            return FakeProcess(b"1.2.0\n")
        runtime_config = json.loads(kwargs["env"]["OPENCODE_CONFIG_CONTENT"])
        assert runtime_config["permission"] == {"*": "deny"}
        assert runtime_config["mcp"] == {}
        assert not (kwargs["cwd"] / "gateway.json").exists()
        assert "classify" not in args
        assert kwargs["stdin"].read() == b"classify"
        return FakeProcess(b'{"type":"tool_use","part":{}}\n')

    monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn)
    with pytest.raises(RuntimeError, match="不允许工具调用"):
        _ = [event async for event in run_opencode_stream(TextInference("classify"))]


@pytest.mark.parametrize('status', [400, 409, 422, 503])
def test_bridge_retains_public_gateway_error_without_leaking_request(tmp_path, status):
    payload = {'code':'STATE_CONFLICT', 'message':'原任务部分完成，缺少5条摘要', 'secret':'must-not-leak'}
    with httpx.Client(transport=httpx.MockTransport(lambda r: httpx.Response(status, json=payload))) as client:
        config = request().model_dump()
        config['capabilities'] = [{'id':'browser.finalize'}]
        bridge = GatewayBridge(config, client, tmp_path/'approval.json')
        result = dispatch(bridge, {'method':'tools/call', 'params':{'name':'execute',
                    'arguments':{'tool':'browser.finalize', 'arguments':{'task_id':'original'}}}})
        assert result['isError'] is True
        detail = json.loads(result['content'][0]['text'])
        assert detail['status'] == status and detail['message'] == payload['message']
        assert 'private-token' not in str(result) and 'must-not-leak' not in str(result)


def test_bridge_non_json_failure_has_safe_fallback(tmp_path):
    with httpx.Client(transport=httpx.MockTransport(lambda r: httpx.Response(502, text='<secret>proxy error</secret>'))) as client:
        config = request().model_dump(); config['capabilities'] = [{'id':'browser.finalize'}]
        bridge = GatewayBridge(config, client, tmp_path/'approval.json')
        result = dispatch(bridge, {'method':'tools/call', 'params':{'name':'execute',
                    'arguments':{'tool':'browser.finalize','arguments':{}}}})
        assert result['isError'] and 'secret' not in str(result)
        assert json.loads(result['content'][0]['text'])['status'] == 502


def test_business_modeling_skill_is_discoverable_by_cli_without_gateway_calls(tmp_path):
    from app.agent.opencode_runtime import gateway_payload
    config = json.loads(gateway_payload(request()))
    def unexpected(request):
        raise AssertionError("Skill discovery must not call the project gateway")
    with httpx.Client(transport=httpx.MockTransport(unexpected)) as client:
        bridge = GatewayBridge(config, client, tmp_path / 'approval.json')
        index = bridge.call('find_skills', {})
        assert all(set(item) == {'name', 'description'} for item in index)
        assert any(item['name'] == 'business-knowledge-modeling' for item in index)
        [skill] = bridge.call('find_skills', {'name': 'business-knowledge-modeling'})
        for name in ('业务流程图.md', '业务缺口报告.md', '业务梳理报告.md'):
            assert name in skill['instructions']
        assert 'resource.read' in skill['instructions']
        assert 'work.execute_implementation' in skill['instructions']
        assert all(view in skill['instructions'] for view in ('"view":"FLOW"', '"view":"GAPS"', '"view":"REPORT"'))
        [entry] = bridge.call('catalog', {'query': 'find_skills'})
        assert entry['id'] == 'find_skills' and entry['mode'] == 'READ'
        assert entry['inputSchema']['properties']['name']['type'] == 'string'
        assert bridge.call('execute', {'tool': 'find_skills', 'arguments': {'name': skill['name']}}) == [skill]
        assert bridge.call('find_skills', {'name': '../.env'}) == []
        assert bridge.call('execute', {'tool': 'find_skills', 'arguments': {'name': '../.env'}}) == []
        assert bridge.calls == 0
        assert not (tmp_path / 'approval.json').exists()


def test_only_confirmed_guided_dispatch_hands_the_turn_to_studio(tmp_path):
    config = request().model_dump()
    config['capabilities'] = [{'id':'work.run_components'}]
    replies = iter([{'success':True}, {'success':False, 'guidedBrowserRun':'x'},
                    {'success':True, 'taskComplete':False, 'guidedBrowserRun':'run-id'}])
    with httpx.Client(transport=httpx.MockTransport(lambda req: httpx.Response(200,json=next(replies)))) as client:
        bridge = GatewayBridge(config, client, tmp_path/'approval.json')
        for dispatched in [False,False,True]:
            bridge.call('execute', {'tool':'work.run_components','arguments':{}})
            assert (tmp_path/'guided.pending').exists() == dispatched

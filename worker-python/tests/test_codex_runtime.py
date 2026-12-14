import asyncio
import json
from pathlib import Path

import pytest

from app.agent.codex_runtime import codex_command, run_codex_stream
from app.agent.runtime import ContinuousAgentRequest
from app.config import Settings
from app.llm import llm


def request():
    return ContinuousAgentRequest(run_id='r', session_id='s', goal='核对资料', page='project-home',
        project_id='p', capabilities=[], gateway_url='http://localhost:8080', gateway_token='private-token', timeout_seconds=2)


def test_runtime_switch_and_invalid_value():
    for mode in ('codex-cli', 'opencode', 'deep-agents'):
        assert Settings(_env_file=None, agent_runtime=mode).agent_runtime == mode
    with pytest.raises(ValueError):
        Settings(_env_file=None, agent_runtime='typo')


def test_command_exposes_only_platform_mcp_and_restricts_host_tools(monkeypatch):
    monkeypatch.setattr(llm, '_codex_cli_model', lambda: 'test-model')
    command = codex_command('/codex', Path('/tmp/run'), request())
    assert '--ignore-user-config' in command
    assert command[command.index('--sandbox') + 1] == 'read-only'
    assert 'shell_tool' in command and 'plugins' in command
    assert 'mcp_servers.finflow.required=true' in command
    assert 'private-token' not in str(command)


def test_codex_exposes_every_registered_mcp_tool(monkeypatch, tmp_path):
    import httpx
    from app.agent.opencode_bridge import GatewayBridge, dispatch
    from app.agent.opencode_runtime import gateway_payload
    monkeypatch.setattr(llm, '_codex_cli_model', lambda: '')
    req = request()
    command = codex_command('/codex', tmp_path, req)
    enabled = next(arg.split('=', 1)[1] for arg in command if arg.startswith('mcp_servers.finflow.enabled_tools='))
    with httpx.Client() as client:
        bridge = GatewayBridge(json.loads(gateway_payload(req)), client, tmp_path / 'approval.json')
        registered = dispatch(bridge, {'method': 'tools/list'})['tools']
        assert set(json.loads(enabled)) == {tool['name'] for tool in registered}
        assert 'find_skills' in json.loads(enabled)
        response = dispatch(bridge, {'method': 'tools/call', 'params': {'name': 'find_skills', 'arguments': {'name': 'business-knowledge-modeling'}}})
        assert not response.get('isError')
        assert '业务梳理报告.md' in json.loads(response['content'][0]['text'])[0]['instructions']


class Input:
    def write(self, value):
        assert b'private-token' not in value
    async def drain(self):
        pass
    def close(self):
        pass


class Process:
    returncode = 0
    def __init__(self, events):
        self.stdin = Input()
        self.stdout = asyncio.StreamReader()
        self.stdout.feed_data(('\n'.join(json.dumps(e) for e in events) + '\n').encode())
        self.stdout.feed_eof()
    async def wait(self):
        return 0


@pytest.mark.asyncio
@pytest.mark.parametrize('outcome', ['completed', 'reconnect', 'incomplete', 'error', 'approval', 'guided', 'timeout', 'cancel'])
async def test_stream_terminal_approval_and_cleanup(monkeypatch, outcome):
    monkeypatch.setattr(llm, '_codex_cli_path', lambda: '/codex')
    monkeypatch.setattr(llm, '_codex_cli_model', lambda: '')
    monkeypatch.setattr(llm, '_codex_cli_environment', lambda _: {'PATH': '/bin', 'SECRET': 'never-forward'})
    stopped = []
    async def stop(process):
        stopped.append(process)
    async def spawn(*args, **kwargs):
        root = Path(kwargs['cwd'])
        assert 'SECRET' not in kwargs['env']
        assert (root / 'gateway.json').stat().st_mode & 0o777 == 0o600
        if outcome == 'guided':
            (root / 'guided.pending').touch()
        if outcome == 'approval':
            (root / 'approval.json').write_text(json.dumps({'toolName': 'resource.delete', 'arguments': {'resource_id': 'f'}}))
        events = [
            {'type': 'item.completed', 'item': {'id': 'intro', 'type': 'agent_message', 'text': '正在处理'}},
            {'type': 'item.updated', 'item': {'id': 'final', 'type': 'agent_message', 'text': '已'}},
            {'type': 'item.completed', 'item': {'id': 'final', 'type': 'agent_message', 'text': '已完成'}},
        ]
        if outcome in {'completed', 'reconnect'}:
            events.append({'type': 'turn.completed', 'usage': {'input_tokens': 120, 'output_tokens': 30, 'cached_input_tokens': 80}})
        if outcome == 'reconnect':
            events.insert(0, {'type': 'error', 'message': 'Reconnecting...'})
        if outcome == 'cancel':
            async def cancel():
                raise asyncio.CancelledError()
            process = Process(events)
            process.stdout.readline = cancel
            return process
        if outcome == 'error':
            events = [{'type': 'turn.failed', 'error': 'secret'}]
        return Process(events)
    monkeypatch.setattr(asyncio, 'create_subprocess_exec', spawn)
    monkeypatch.setattr('app.agent.codex_runtime.stop_process', stop)
    req = request()
    if outcome == 'timeout':
        req.timeout_seconds = 0
    if outcome in {'incomplete', 'error', 'timeout', 'cancel'}:
        with pytest.raises((RuntimeError, TimeoutError, asyncio.CancelledError)):
            _ = [event async for event in run_codex_stream(req)]
    else:
        events = [event async for event in run_codex_stream(req)]
        assert events[-1]['type'] == ('waiting_confirmation' if outcome == 'approval' else 'completed')
        if outcome == 'guided':
            assert '我的工作' in events[-1]['content']
        elif outcome != 'approval':
            assert events[-1]['content'] == '已完成'
            start, = [e for e in events if e['type'] == 'model_start']
            assert start['callId'] and start['model']
            assert [e for e in events if e['type'] == 'usage'] == [
                {**start, 'type':'usage', 'inputTokens':120, 'outputTokens':30, 'cachedInputTokens':80}]
            assert [e['message'] for e in events if e['type'] == 'message'] == ['正在处理', '已', '已完成']
    assert stopped


@pytest.mark.asyncio
async def test_missing_codex_does_not_fall_back(monkeypatch):
    monkeypatch.setattr(llm, '_codex_cli_path', lambda: None)
    with pytest.raises(RuntimeError, match='CODEX_CLI_PATH'):
        _ = [event async for event in run_codex_stream(request())]

@pytest.mark.parametrize("detail, expected", [
    ({"message": "429 Too Many Requests sk-private"}, "429"),
    ("401 unauthorized", "登录凭证"),
    ("model not found", "模型不可用"),
    ("stream disconnected", "连接失败"),
    ("Codex CLI 生成超时", "模型生成超时"),
    ("固定工序模型生成两次超时", "两次超时"),
    ("固定工序模型生成达到总时限", "总时限"),
    ("MCP initialization failed", "工具连接"),
])
def test_failure_classification_is_actionable_without_secrets(detail, expected):
    from app.agent.codex_runtime import codex_failure_message
    message = codex_failure_message(detail)
    assert expected in message
    assert "sk-private" not in message

@pytest.mark.parametrize("selected", ["codex-cli", "opencode"])
def test_http_dispatch_uses_session_runtime_not_server_default(monkeypatch, selected):
    from fastapi.testclient import TestClient
    from app.api.app import app
    from app.config import settings
    from app.agent import codex_runtime, opencode_runtime
    seen = []
    async def codex(req):
        seen.append("codex-cli")
        yield {"type": "final", "content": "ok"}
    async def opencode(req):
        seen.append("opencode")
        yield {"type": "final", "content": "ok"}
    monkeypatch.setattr(settings, "agent_runtime", "deep-agents")
    monkeypatch.setattr(codex_runtime, "run_codex_stream", codex)
    monkeypatch.setattr(opencode_runtime, "run_opencode_stream", opencode)
    payload=request().model_dump(by_alias=True)
    payload["runtime"] = selected
    response=TestClient(app).post("/v1/agent/runs/stream", json=payload)
    assert response.status_code == 200
    assert seen == [selected]


def test_http_rejects_unknown_runtime_before_execution():
    from fastapi.testclient import TestClient
    from app.api.app import app
    payload=request().model_dump(by_alias=True)
    payload["runtime"]="unknown"
    assert TestClient(app).post("/v1/agent/runs/stream",json=payload).status_code == 422


def test_desktop_cli_discovery_survives_bundle_update(monkeypatch):
    from app.llm import settings
    from unittest.mock import patch
    modern = "/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex"
    legacy = "/Applications/ChatGPT.app/Contents/Resources/codex"
    monkeypatch.setattr(settings, "codex_cli_path", "/missing/codex")
    monkeypatch.setattr("app.llm.shutil.which", lambda _: None)
    with patch.object(Path, "is_file", lambda self: str(self) in (modern, legacy)), patch("app.llm.os.access", lambda path, mode: path == modern):
        assert llm._codex_cli_path() == modern
    with patch.object(Path, "is_file", lambda self: str(self) == legacy), patch("app.llm.os.access", lambda path, mode: True):
        assert llm._codex_cli_path() == legacy

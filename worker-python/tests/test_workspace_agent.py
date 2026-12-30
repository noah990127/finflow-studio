"""Boundary checks on the real continuous request, CLI command line and stdio MCP dispatch."""
import json
from pathlib import Path

import pytest

from app.agent.codex_runtime import codex_command
from app.agent.opencode_bridge import GatewayBridge, dispatch
from app.agent.opencode_runtime import task_prompt, gateway_payload
from app.agent.runtime import ContinuousAgentRequest
from app.config import settings


def team(**overrides):
    data = dict(workspace="TEAM", runtime="opencode", run_id="team-1", session_id="team-1",
                goal="整理本周风险", page="team", max_tool_calls=8,
                gateway_url="http://localhost:1", gateway_token="private-token",
                capabilities=[dict(id="task.search", title="任务", description="查询", mode="READ", risk="READ_ONLY")])
    return ContinuousAgentRequest(**{**data, **overrides})


def test_team_report_prompt_requires_period_scope_and_evidence_without_granting_tools():
    request = team(goal="本周汇报并建议谁能接手")
    prompt = task_prompt(request)
    assert "最近七天和本周一至今" in prompt
    assert "已提交不能算验收完成" in prompt
    assert "少量可见任务不能证明空闲" in prompt
    assert "未查全" in prompt and "待确认" in prompt
    assert request.goal in prompt and "private-token" not in prompt
    assert [tool["id"] for tool in json.loads(gateway_payload(request))["capabilities"]] == ["task.search"]


def test_scoped_mcp_has_no_personal_tools_or_prompt_credentials(tmp_path):
    request = team()
    payload = json.loads(gateway_payload(request))
    assert payload["skill_catalog"] == []
    assert request.goal in task_prompt(request)
    assert "private-token" not in task_prompt(request)
    command = codex_command("/codex", Path("/tmp/run"), request)
    assert 'mcp_servers.finflow.enabled_tools=["task_search"]' in command
    bridge = GatewayBridge(payload, None, tmp_path / "approval.json")
    tools = dispatch(bridge, {"method": "tools/list"})["tools"]
    assert [t["name"] for t in tools] == ["task_search"]
    assert tools[0]["description"] == "查询"
    for name, args in [("catalog", {}), ("task_create_draft", {}), ("find_skills", {}), ("workflow_status", {"run_id": "personal"}),
                       ("execute", {"tool": "find_skills"}), ("execute", {"tool": "task.create_draft"}),
                       ("execute", {"tool": "browser.delegate"})]:
        with pytest.raises(ValueError):
            bridge.call(name, args)


@pytest.mark.asyncio
@pytest.mark.parametrize("invalid", [
    {"workspace": "PERSONAL"}, {"project_id": "private"}, {"runtime": "codex-cli"},
    {"session_id": "private"}, {"max_tool_calls": 17},
    {"capabilities": [dict(id="meeting.prepare_management", title="会议", description="提议", mode="WRITE", risk="HIGH")]},
    {"capabilities": [dict(id="meeting.confirm", title="会议", description="确认", mode="PROPOSE", risk="CONFIRM_REQUIRED")]}, {"resume": True}, {"execution_mode": "AUTO"},
    {"capabilities": [dict(id="send", title="发信", description="外发", mode="WRITE", risk="HIGH")]},
])
async def test_invalid_context_stops_before_starting_a_cli(monkeypatch, invalid):
    from app.api.app import run_continuous_agent
    monkeypatch.setattr(settings, "agent_runtime", "opencode")
    monkeypatch.setattr(settings, "agent_enabled", True)
    response = await run_continuous_agent(team(**invalid))
    events = [json.loads(line) async for line in response.body_iterator]
    assert len(events) == 1 and events[0]["type"] == "error"
    assert "Invalid" in events[0]["message"]


@pytest.mark.asyncio
async def test_global_shutdown_rejects_both_workspaces(monkeypatch):
    from app.api.app import run_continuous_agent, health
    monkeypatch.setattr(settings, "agent_enabled", False)
    assert not (await health())["scopedAgent"]
    for request in (team(), team(workspace="PERSONAL", run_id="private")):
        response = await run_continuous_agent(request)
        events = [json.loads(line) async for line in response.body_iterator]
        assert len(events) == 1 and "关闭" in events[0]["message"]


def test_team_meeting_tool_only_proposes_a_category(tmp_path):
    import httpx
    from app.agent.opencode_bridge import TEAM_MEETING_TOOL

    request = team(max_tool_calls=16, capabilities=[
        dict(id=TEAM_MEETING_TOOL, title="会议", description="绑定会议", mode="PROPOSE", risk="CONFIRM_REQUIRED")])
    sent = []
    def handler(req):
        sent.append(json.loads(req.content))
        return httpx.Response(200, json={"success": True, "output": "尚未执行"})
    with httpx.Client(transport=httpx.MockTransport(handler)) as client:
        pending = tmp_path / "approval.json"
        bridge = GatewayBridge(json.loads(gateway_payload(request)), client, pending)
        assert [tool["name"] for tool in bridge.tools()] == ["meeting_prepare_management"]
        for args in ({"input": "ENABLE", "confirmed": True}, {"input": "BIND", "deviceId": "other"},
                     {"input": "CONFIRM"}, {"input": "UNBIND", "previewId": "x"}, {}):
            with pytest.raises(ValueError):
                bridge.call("meeting_prepare_management", args)
        bridge.call("meeting_prepare_management", {"input": "BIND_ENABLE"})
        assert sent == [{"tool": TEAM_MEETING_TOOL, "arguments": {"input": "BIND_ENABLE"}}]
        assert not pending.exists()


def test_task_proposals_cannot_select_an_identity_or_inject_confirmation(tmp_path):
    import httpx
    from app.agent.opencode_bridge import TEAM_TASK_TOOL, allowed_team_tool
    assert not allowed_team_tool(TEAM_TASK_TOOL, "READ", "READ_ONLY")
    assert not allowed_team_tool(TEAM_TASK_TOOL, "WRITE", "CONFIRM_REQUIRED")
    request = team(capabilities=[dict(id=TEAM_TASK_TOOL, title="任务", description="核对任务",
                                      mode="PROPOSE", risk="CONFIRM_REQUIRED")])
    assert 'mcp_servers.finflow.enabled_tools=["task_prepare_action"]' in codex_command("/codex", tmp_path, request)
    assert "task_prepare_action" in task_prompt(request)
    sent = []

    def handler(req):
        sent.append(json.loads(req.content))
        return httpx.Response(200, json={"success": True, "output": "尚未提交"})

    with httpx.Client(transport=httpx.MockTransport(handler)) as client:
        bridge = GatewayBridge(json.loads(gateway_payload(request)), client, tmp_path / "approval.json")
        base = dict(input="1", action="PROGRESS", progress=60, note="完成校验")
        for change in (dict(confirmed=True), dict(taskId="raw"), dict(input="0"), dict(action="ACCEPT"),
                       dict(progress=True), dict(progress=101), dict(tenant="other"), dict(owner="a"), dict(version=1)):
            with pytest.raises(ValueError):
                bridge.call("task_prepare_action", base | change)
        bridge.call("task_prepare_action", base)
        assert sent == [{"tool": TEAM_TASK_TOOL, "arguments": base}]


def test_connection_tools_cannot_override_owner_or_granted_sources(tmp_path):
    import httpx
    caps = [dict(id="workspace.search", title="读", description="查邮件", mode="READ", risk="READ_ONLY",
                 inputSchema={"properties": {"source": {"enum": ["MAIL"]}, "input": {"maxLength": 100}}}),
            dict(id="workspace.prepare", title="草稿", description="拟邮件", mode="PROPOSE", risk="CONFIRM_REQUIRED",
                 inputSchema={"properties": {"action": {"enum": ["SEND_MAIL"]}, "text": {"maxLength": 2000}}})]
    request = team(capabilities=caps)
    sent = []

    def handler(req):
        sent.append(json.loads(req.content))
        return httpx.Response(200, json={"success": True, "output": "核对"})

    with httpx.Client(transport=httpx.MockTransport(handler)) as client:
        bridge = GatewayBridge(json.loads(gateway_payload(request)), client, tmp_path / "approval.json")
        for args in (dict(source="ISSUES"), dict(source="MAIL", employeeId="other")):
            with pytest.raises(ValueError):
                bridge.call("workspace_search", args)
        for args in (dict(action="SEND_MAIL", confirmed=True), dict(action="SEND_MAIL", recipient="someone")):
            with pytest.raises(ValueError):
                bridge.call("workspace_prepare", args)
        bridge.call("workspace_search", dict(source="MAIL", input="采购"))
        bridge.call("workspace_prepare", dict(action="SEND_MAIL", text="核对结果"))
        assert [item["tool"] for item in sent] == ["workspace.search", "workspace.prepare"]


def test_textual_tool_requests_are_not_results():
    from app.api.app import verify_team_reply
    for text in ('{"name": "task.search", "arguments": {}}', '<tool_call>task.search</tool_call>'):
        with pytest.raises(ValueError):
            verify_team_reply(text)
    verify_team_reply('{"title": "会议议程"}')

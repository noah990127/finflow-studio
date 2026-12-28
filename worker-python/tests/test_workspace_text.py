"""A single site configuration drives both interactive and inference-only uses."""
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread

import pytest

from app import workspace_text
from app.agent.model_config import AgentModelConfig
from app.api.app import health
from app.config import Settings, settings
from app.fixed_work import FixedModelRequest, execute_model, model_snapshot
from app.llm import llm


def provider(path, *, base="https://inference.example/v1", secret="private-key", extra=None):
    options = {"apiKey": secret, "baseURL": base, **(extra or {})}
    path.write_text(json.dumps({"provider": {"approved": {"npm": "@ai-sdk/openai-compatible", "options": options}}}))


@pytest.fixture
def site(tmp_path, monkeypatch):
    path = tmp_path / "approved.json"
    provider(path)
    monkeypatch.setattr(settings, "agent_enabled", True)
    monkeypatch.setattr(settings, "agent_runtime", "opencode")
    monkeypatch.setattr(settings, "opencode_provider_config", str(path))
    monkeypatch.setattr(settings, "opencode_model", "approved/one")
    monkeypatch.setattr(settings, "opencode_cli_path", "/missing/opencode")
    monkeypatch.setattr(settings, "llm_provider", "deepseek")
    monkeypatch.setattr(settings, "deepseek_api_key", "unrelated")
    monkeypatch.setattr(settings, "fixed_model_provider", "deepseek")
    return path


@pytest.mark.asyncio
async def test_shared_site_snapshot_is_tool_free_and_pins_model_and_endpoint(site, monkeypatch):
    readiness = await health()
    assert readiness["workspaceTextSelected"] and readiness["workspaceText"]
    assert not readiness["scopedAgent"]  # The direct text API can work without an installed CLI.
    snapshot = model_snapshot()
    assert snapshot["model"] == llm.model == "approved/one"
    assert snapshot["runtime"] == llm.provider == "opencode"
    assert snapshot["executor"] == "workspace-text-v1" and snapshot["tools"] == []
    assert len(snapshot["hash"]) == 64
    public = repr((snapshot, readiness, workspace_text.resolve()))
    assert "private-key" not in public and str(site) not in public
    provider(site, secret="rotated")
    assert model_snapshot() == snapshot
    request = FixedModelRequest(snapshot=snapshot, prompt="propose")
    monkeypatch.setattr(settings, "opencode_model", "approved/other")
    with pytest.raises(ValueError, match="配置已变化"):
        await execute_model(request)
    monkeypatch.setattr(settings, "opencode_model", snapshot["model"])
    provider(site, base="https://elsewhere.example/v1")
    with pytest.raises(ValueError, match="配置已变化"):
        await execute_model(request)
    request.configuration = AgentModelConfig(base_url="https://personal.example/v1", api_key="other", model="one")
    with pytest.raises(ValueError, match="不接受个人配置"):
        await execute_model(request)
    with pytest.raises(ValueError, match="不接受个人配置"):
        model_snapshot(request.configuration)


@pytest.mark.asyncio
@pytest.mark.parametrize("bad", ["https://person:secret@api.example", "http://api.example", "https://api.example?key=secret"])
async def test_broken_site_never_falls_back_to_personal_or_legacy_service(site, bad):
    provider(site, base=bad)
    probe = await health()
    assert probe["workspaceTextSelected"] and not probe["workspaceText"]
    assert not probe["llmConfigured"]
    assert "secret" not in repr(probe)
    with pytest.raises(ValueError, match="工作台模型配置无效") as failure:
        await llm.complete("private", "source")
    assert "secret" not in str(failure.value)
    with pytest.raises(ValueError):
        model_snapshot()


@pytest.mark.asyncio
async def test_old_workflow_requires_exact_original_transport(site, monkeypatch):
    monkeypatch.setattr(settings, "agent_enabled", False)
    historical = model_snapshot()
    assert historical["executor"] == "direct-api-v2"
    assert not (await health())["workspaceText"]
    monkeypatch.setattr(settings, "agent_enabled", True)
    assert model_snapshot()["executor"] == "workspace-text-v1"

    async def invoke(transport, configuration, prompt, user, **kwargs):
        assert transport == "deepseek" and configuration is None
        return "existing"

    monkeypatch.setattr("app.fixed_work.complete_api_text", invoke)
    completed = await execute_model(FixedModelRequest(snapshot=historical, prompt="run"))
    assert completed["content"] == "existing"
    monkeypatch.setattr(settings, "agent_enabled", False)
    with pytest.raises(ValueError, match="未启用"):
        await execute_model(FixedModelRequest(snapshot={"executor": "workspace-text-v1"}, prompt="run"))


@pytest.mark.asyncio
async def test_cli_uses_its_pinned_inference_only_transport_and_receipts(site, monkeypatch):
    provider(site, extra={"headers": {"X-Custom": "token"}})
    monkeypatch.setattr("app.workspace_text.shutil.which", lambda _: "/allowed/opencode")
    snapshot = model_snapshot()
    assert snapshot["transport"] == "isolated-cli" and "token" not in repr(snapshot)

    async def run(request):
        from app.agent.opencode_runtime import TextInference
        assert isinstance(request, TextInference)
        assert "gateway_token" not in vars(request)
        assert tuple(request.providers) == ("approved",)
        assert "JSON" in request.prompt
        yield {"type": "usage", "inputTokens": 12, "outputTokens": 3}
        yield {"type": "completed", "content": '{"title":"验收"}'}

    monkeypatch.setattr("app.agent.opencode_runtime.run_opencode_stream", run)
    result = await execute_model(FixedModelRequest(snapshot=snapshot, prompt="write", includeUsage=True, jsonOutput=True))
    assert result["usage"] == dict(inputTokens=12, outputTokens=3, cachedInputTokens=None)
    assert result["content"] == '{"title":"验收"}'


@pytest.mark.asyncio
async def test_codex_cli_snapshot_does_not_need_another_model_address_or_key(site, monkeypatch):
    monkeypatch.setattr(settings, "agent_runtime", "codex-cli")
    monkeypatch.setattr(settings, "codex_cli_model", "site-model")
    monkeypatch.setattr(llm, "_codex_cli_path", lambda: "/approved/codex")
    assert Settings(_env_file=None, agent_runtime="codex-cli").explicit_runtime
    snapshot = model_snapshot()
    assert snapshot["model"] == "site-model" and snapshot["baseUrl"] == ""

    async def text(prompt, user, **kwargs):
        assert kwargs["pinned_model"] == "site-model"
        return "done"

    monkeypatch.setattr(llm, "_complete_codex_cli", text)
    done = await execute_model(FixedModelRequest(snapshot=snapshot, prompt="work"))
    assert done["content"] == "done"


@pytest.mark.asyncio
async def test_one_opencode_profile_for_meeting_and_general_text_including_stream(site, monkeypatch):
    calls = []

    class Endpoint(BaseHTTPRequestHandler):
        def do_POST(self):
            request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            calls.append((self.path, self.headers["Authorization"], request))
            events = [{"choices": [{"delta": {"content": "成功"}, "finish_reason": "stop"}]},
                      {"choices": [], "usage": {"prompt_tokens": 17, "completion_tokens": 2}}]
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            for event in events:
                self.wfile.write(("data: " + json.dumps(event) + "\n\n").encode())

        def log_message(self, *args):
            pass

    monkeypatch.setenv("NO_PROXY", "127.0.0.1")
    with ThreadingHTTPServer(("127.0.0.1", 0), Endpoint) as http:
        provider(site, base=f"http://127.0.0.1:{http.server_port}/v1")
        thread = Thread(target=http.serve_forever, daemon=True)
        thread.start()
        try:
            snapshot = model_snapshot()
            result = await execute_model(FixedModelRequest(snapshot=snapshot, prompt="minutes", includeUsage=True, jsonOutput=True))
            assert result["content"] == "成功" and result["usage"]["inputTokens"] == 17
            assert await llm.complete("draft", "source") == "成功"
            assert [s async for s in llm.stream_complete("draft", "source")] == ["成功"]
        finally:
            http.shutdown()
            thread.join()
    assert len(calls) == 3
    assert calls[0][2]["response_format"] == {"type": "json_object"}
    assert all("response_format" not in body for _, _, body in calls[1:])
    for path, auth, body in calls:
        assert path == "/v1/chat/completions" and auth == "Bearer private-key"
        assert body["model"] == "one" and "tools" not in body


def test_check_model_reports_site_and_probes_only_approved_transport(site, monkeypatch, capsys):
    import logging
    import sys
    from app import check_model

    calls = []

    async def probe(request):
        calls.append(request.snapshot["runtime"])
        return {"content": "HARMONY"}

    monkeypatch.setattr("app.fixed_work.execute_model", probe)
    monkeypatch.setattr(logging, "disable", lambda *args: None)

    def check(code, *flags):
        monkeypatch.setattr(sys, "argv", ["check_model", *flags])
        assert check_model.main() == code
        body = capsys.readouterr().out
        assert "private-key" not in body and "inference.example" not in body
        return json.loads(body)

    assert check(0) == dict(provider="workspace", runtime="opencode", ok=True, stage="configuration")
    assert check(1, "--probe", "--allow-cli-default")["stage"] == "base_url_mismatch"
    assert check(1, "--probe", "--expected-base-url", "https://other.example/v1")["stage"] == "base_url_mismatch"
    assert not calls
    assert check(0, "--probe", "--expected-base-url", "https://inference.example/v1")["ok"]
    monkeypatch.setattr(settings, "agent_runtime", "codex-cli")
    monkeypatch.setattr(settings, "codex_cli_model", "site")
    monkeypatch.setattr(llm, "_codex_cli_path", lambda: "/approved/codex")
    assert check(0)["runtime"] == "codex-cli"
    assert check(1, "--probe", "--expected-base-url", "https://other.example/v1")["stage"] == "base_url_mismatch"
    assert calls == ["opencode"]
    assert check(0, "--probe", "--allow-cli-default")["ok"]
    assert calls == ["opencode", "codex-cli"]


@pytest.mark.asyncio
async def test_site_rejects_credential_as_model_and_invalid_explicit_cli_path(site, monkeypatch):
    monkeypatch.setattr(settings, "opencode_model", "approved/sk-12345678901234")
    readiness = await health()
    assert not readiness["workspaceText"] and "123456789" not in repr(readiness)
    monkeypatch.setattr(settings, "agent_runtime", "codex-cli")
    monkeypatch.setattr(settings, "codex_cli_path", "/missing/approved-codex")
    monkeypatch.setattr("app.llm.shutil.which", lambda value: "/usr/bin/codex" if value == "codex" else None)
    assert not (await health())["workspaceText"]


@pytest.mark.asyncio
async def test_site_cli_alias_destination_is_pinned(site, monkeypatch):
    monkeypatch.setattr("app.workspace_text.shutil.which", lambda _: "/allowed/opencode")
    approval = json.loads(site.read_text())
    alias = {"id": "v1"}
    approval["provider"]["approved"]["models"] = {"one": alias}
    site.write_text(json.dumps(approval))
    snapshot = model_snapshot()
    assert snapshot["resolvedModel"] == "v1"
    alias["id"] = "v2"
    site.write_text(json.dumps(approval))
    with pytest.raises(ValueError, match="配置已变化"):
        await execute_model(FixedModelRequest(snapshot=snapshot, prompt="work"))


@pytest.mark.asyncio
async def test_cli_unwraps_only_fenced_single_object_when_requested(site, monkeypatch):
    monkeypatch.setattr(settings, "agent_runtime", "codex-cli")
    monkeypatch.setattr(settings, "codex_cli_model", "site-model")
    monkeypatch.setattr(llm, "_codex_cli_path", lambda: "/approved/codex")
    sample = '{"text":"```","nested":{"one":1}}'
    fenced = "```json\n" + sample + "\n```"

    async def text(prompt, user, **kwargs):
        return answer

    monkeypatch.setattr(llm, "_complete_codex_cli", text)
    profile = workspace_text.resolve()
    answer = fenced
    assert await workspace_text.infer(profile, "test", "data", json_output=True) == sample
    assert await workspace_text.infer(profile, "test", "data") == fenced
    for answer in (fenced + " warning", "preamble " + fenced, fenced + "\n" + fenced, "```json\n[]\n```",
                   "```\n{}{}\n```", "```json\n{} // note\n```", '```json\n{"x":NaN}\n```'):
        assert await workspace_text.infer(profile, "test", "data", json_output=True) == answer


@pytest.mark.asyncio
async def test_site_rejects_session_endpoint_override_before_any_request(site):
    from app.agent.model_text import complete_text
    from app.agent.runtime import AgentPlanRequest, plan_with_agent
    override = AgentModelConfig(base_url="https://private.example", api_key="private", model="mine")
    request = AgentPlanRequest(goal="private", page="x", capabilities=[], model_config=override)
    with pytest.raises(ValueError, match="不接受个人配置"):
        await plan_with_agent(request)
    with pytest.raises(ValueError, match="不接受个人配置"):
        await complete_text("extract", "private", override)

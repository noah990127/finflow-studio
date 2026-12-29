"""Small stdio MCP transport for the authenticated Java tool gateway.

No planning or model calls live here. Tokens are read from an owner-only run file,
never from model-visible tool arguments. Stdout is reserved for JSON-RPC.
"""
import json
import sys
from pathlib import Path

import httpx


TEAM_TASK_TOOL = "task.prepare_action"
TEAM_TASK_ACTIONS = ("CLAIM", "PROGRESS", "BLOCK", "RESUME", "SUBMIT", "GUIDANCE", "REMIND")
TEAM_MEETING_TOOL = "meeting.prepare_management"
TEAM_MEETING_ACTIONS = ("BIND", "BIND_ENABLE", "ENABLE", "PAUSE", "UNBIND")


def allowed_team_tool(tool, mode, risk):
    if tool in {TEAM_MEETING_TOOL, TEAM_TASK_TOOL, "workspace.prepare"}:
        return mode == "PROPOSE" and risk == "CONFIRM_REQUIRED"
    return mode == "READ" and risk == "READ_ONLY"


def team_functions(capabilities):
    """Only typed reads and non-executing proposals are available."""
    functions = {}
    for item in capabilities:
        name = item["id"].replace(".", "_")
        if (not name.isascii() or not name.isidentifier() or name in functions
                or name in {"find_skills", "workflow_status", "catalog", "execute"}
                or not allowed_team_tool(item["id"], item["mode"], item["risk"])):
            raise ValueError("Invalid team capability")
        functions[name] = item
    return functions


def mcp_tools(team=False, capabilities=()):
    tools = [
        {"name": "find_skills", "description": "Discover reusable Agent methods by listing skill names and descriptions; supply an exact name to load its instructions.",
         "inputSchema": {"type": "object", "properties": {"name": {"type": "string"}}, "additionalProperties": False}},
        {"name": "catalog", "description": "Find platform tools and their exact input schemas.",
         "inputSchema": {"type": "object", "properties": {"query": {"type": "string"}}}},
        {"name": "execute", "description": "Execute a discovered platform tool. Use work.plan_components and work.run_components for technical-first work; business stages are a projection.",
         "inputSchema": {"type": "object", "properties": {"tool": {"type": "string"}, "arguments": {"type": "object"}}, "required": ["tool", "arguments"]}},
        {"name": "workflow_status", "description": "Check an already started workflow run, including final artifact references.",
         "inputSchema": {"type": "object", "properties": {"run_id": {"type": "string"}}, "required": ["run_id"]}},
    ]
    if team:
        return [{"name": name, "description": item["description"], "inputSchema": item["inputSchema"]}
                for name, item in team_functions(capabilities).items()]
    return tools


def mcp_tool_names(team=False, capabilities=()):
    return [tool["name"] for tool in mcp_tools(team, capabilities)]


class GatewayBridge:
    def __init__(self, config, client, pending_path):
        self.config = config
        self.client = client
        self.pending_path = pending_path
        self.team = config.get("workspace") == "TEAM"
        self.calls = 0
        self.capabilities = {c["id"]: c for c in config["capabilities"]}

    def tools(self):
        return mcp_tools(self.team, self.config["capabilities"])

    def call(self, name, arguments):
        if self.team:
            item = team_functions(self.config["capabilities"]).get(name)
            if not item or not isinstance(arguments, dict):
                raise ValueError("Unsupported team tool")
            if item["id"] == TEAM_MEETING_TOOL and (
                    set(arguments) != {"input"} or arguments["input"] not in TEAM_MEETING_ACTIONS):
                raise ValueError("Only a meeting operation category can be proposed")
            if item["id"] in {"workspace.search", "workspace.prepare"}:
                props = item["inputSchema"]["properties"]
                key = "source" if item["id"] == "workspace.search" else "action"
                if (arguments.get(key) not in props[key]["enum"] or set(arguments) - props.keys()
                        or any(type(v) is not int or not 0 <= v <= 100 if k == "progress" else
                               not isinstance(v, str) or len(v) > props[k].get("maxLength", 32)
                               for k, v in arguments.items())):
                    raise ValueError("Invalid connection request")
            if item["id"] == TEAM_TASK_TOOL:
                index, action = arguments.get("input"), arguments.get("action")
                if (not isinstance(index, str) or not index.isascii() or not index.isdigit()
                        or not 1 <= len(index) <= 2 or index.startswith("0") or action not in TEAM_TASK_ACTIONS
                        or set(arguments) - {"input", "action", "note", "progress", "nextStep"}
                        or any(not isinstance(arguments.get(k, ""), str) or len(arguments.get(k, "")) > limit
                               for k, limit in (("note", 1200), ("nextStep", 400)))
                        or ("progress" in arguments and (type(arguments["progress"]) is not int
                            or not 0 <= arguments["progress"] <= 100))
                        or (action != "PROGRESS" and ("progress" in arguments or arguments.get("nextStep")))
                        or (action in ("CLAIM", "RESUME", "REMIND") and arguments.get("note"))):
                    raise ValueError("Invalid task proposal")
            name, arguments = "execute", {"tool": item["id"], "arguments": arguments}
        # Skill discovery is local to the run's trusted skill snapshot. Support both
        # the direct MCP tool and the catalog/execute path used for platform tools.
        if name == "find_skills" or (name == "execute" and arguments.get("tool") == "find_skills"):
            params = arguments if name == "find_skills" else arguments.get("arguments", {})
            if not isinstance(params, dict):
                raise ValueError("Skill arguments must be an object")
            skills = self.config.get("skill_catalog", [])
            selected = params.get("name")
            if selected:
                return [skill for skill in skills if skill["name"] == selected]
            return [{"name": skill["name"], "description": skill["description"]} for skill in skills]
        if name == "catalog":
            query = str(arguments.get("query", "")).lower()
            skill_tool = next(tool for tool in mcp_tools() if tool["name"] == "find_skills")
            local_skill = {"id": skill_tool["name"], "title": "Load Agent skills", "description": skill_tool["description"],
                           "mode": "READ", "risk": "READ_ONLY", "inputSchema": skill_tool["inputSchema"]}
            capabilities = list(self.capabilities.values())
            capabilities.append(local_skill)
            return [c for c in capabilities if not query or query in json.dumps(c, ensure_ascii=False).lower()]
        self.calls += 1
        if self.calls > self.config["max_tool_calls"]:
            return {"success": False, "error": "Tool budget exhausted; report remaining work."}
        base = self.config["gateway_url"].rstrip("/") + "/internal/assistant/runs/" + self.config["run_id"]
        headers = {"X-Agent-Gateway-Token": self.config["gateway_token"]}
        if name == "workflow_status":
            run_id = str(arguments.get("run_id", ""))
            if not run_id or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_" for c in run_id):
                raise ValueError("Invalid workflow run identifier")
            response = self.client.get(base + "/workflow-runs/" + run_id, headers=headers)
        elif name == "execute":
            capability = self.capabilities.get(arguments.get("tool"))
            if capability is None:
                raise ValueError("Unknown platform tool")
            response = self.client.post(base + "/tools/call", headers=headers, json=arguments)
        else:
            raise ValueError("Unknown MCP tool")
        response.raise_for_status()
        result = response.json()
        if (name == "execute" and arguments.get("tool") == "work.run_components"
                and result.get("success") is True and result.get("guidedBrowserRun")):
            # The workflow now owns the waiting UI. The browser operation is still pending.
            self.pending_path.with_name("guided.pending").touch(mode=0o600)
        if name == "execute" and result.get("failureType") == "AUTHORIZATION":
            self.pending_path.write_text(json.dumps({"toolName": arguments["tool"], "arguments": arguments["arguments"]}), encoding="utf-8")
        return result


def dispatch(bridge, message):
    method = message.get("method")
    if method == "initialize":
        version = message.get("params", {}).get("protocolVersion", "2024-11-05")
        return {"protocolVersion": version if version in {"2024-11-05", "2025-03-26", "2025-06-18"} else "2024-11-05",
                "capabilities": {"tools": {}}, "serverInfo": {"name": "finflow", "version": "1.0.0"}}
    if method == "ping":
        return {}
    if method == "tools/list":
        return {"tools": bridge.tools()}
    if method == "tools/call":
        params = message.get("params", {})
        try:
            value = bridge.call(params.get("name"), params.get("arguments", {}))
            return {"content": [{"type": "text", "text": json.dumps(value, ensure_ascii=False)}]}
        except httpx.HTTPStatusError as error:
            # Forward the gateway's public error contract, never raw response
            # bodies, request URLs, headers or authentication tokens.
            detail = {"success": False, "status": error.response.status_code,
                      "message": "平台请求失败，未确认操作成功；不要自动重复提交。"}
            try:
                body = error.response.json()
                if isinstance(body, dict):
                    for key in ('code', 'message'):
                        if isinstance(body.get(key), str):
                            detail[key] = body[key][:2000]
            except ValueError:
                pass
            return {"isError": True, "content": [{"type": "text", "text": json.dumps(detail, ensure_ascii=False)}]}
        except (ValueError, httpx.HTTPError):
            return {"isError": True, "content": [{"type": "text", "text": "Platform call failed. Check arguments and platform availability; do not assume the operation succeeded."}]}
    raise ValueError("Unsupported method")


def main():
    path = Path(sys.argv[1])
    config = json.loads(path.read_text(encoding="utf-8"))
    with httpx.Client(timeout=config.get("tool_timeout_seconds", 600), trust_env=False) as client:
        bridge = GatewayBridge(config, client, path.parent / "approval.json")
        for line in sys.stdin:
            try:
                message = json.loads(line)
                if "id" not in message:
                    continue
                try:
                    activity = path.parent / "activity.json"
                    activity.write_text(json.dumps({"state": "running"}))
                    try:
                        response = {"jsonrpc": "2.0", "id": message["id"], "result": dispatch(bridge, message)}
                    finally:
                        activity.write_text(json.dumps({"state": "finished"}))
                except ValueError:
                    response = {"jsonrpc": "2.0", "id": message["id"], "error": {"code": -32601, "message": "Unsupported method"}}
            except (ValueError, TypeError):
                response = {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Invalid JSON-RPC"}}
            print(json.dumps(response, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()

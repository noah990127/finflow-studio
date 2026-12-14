"""Offline CLI contract tests for importing a saved MCP tools/list response."""

import json
import runpy
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
CLI = ROOT / "scripts" / "wetask_inventory.py"
BRIDGE = ROOT / "worker-python" / "app" / "agent" / "opencode_bridge.py"
PRIVATE = "private_input_marker"


def tool(name):
    return {"name": name, "inputSchema": {"type": "object", "properties": {}, "required": []}}


class WetaskInventoryTest(unittest.TestCase):
    def invoke(self, payload):
        raw = payload if isinstance(payload, str) else json.dumps(payload)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "tools list.json"
            path.write_text(raw, encoding="utf-8")
            result = subprocess.run(
                [sys.executable, str(CLI), "--file", str(path)],
                stdin=subprocess.DEVNULL, capture_output=True, encoding="utf-8", timeout=10,
            )
        self.assertNotIn(PRIVATE, result.stdout + result.stderr)
        return result

    def inventory(self, payload):
        result = self.invoke(payload)
        self.assertEqual(result.returncode, 0, result.stderr)
        data = json.loads(result.stdout)
        self.assertEqual(data["toolCount"], len(data["tools"]))
        return data["tools"]

    def rejected(self, payload):
        result = self.invoke(payload)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")

    def test_bridge_tools_in_jsonrpc_response(self):
        source = runpy.run_path(str(BRIDGE))["mcp_tools"]()
        tools = self.inventory({"jsonrpc": "2.0", "id": 1, "result": {"tools": source}})
        self.assertEqual([t["name"] for t in tools], sorted(t["name"] for t in source))
        for received, original in zip(tools, sorted(source, key=lambda t: t["name"])):
            self.assertNotIn("description", received)
            schema = received["inputSchema"]
            expected = original["inputSchema"]
            self.assertEqual(schema["type"], "object")
            self.assertCountEqual(schema["required"], expected.get("required", []))
            self.assertEqual(set(schema["properties"]), set(expected["properties"]))

    def test_unwrapped_result_strips_free_text_from_nested_fields(self):
        entry = tool("lookup")
        entry.update(description=PRIVATE, annotations={"title": PRIVATE}, _meta={"note": PRIVATE})
        entry["inputSchema"].update(
            description=PRIVATE, required=["filter"],
            properties={"filter": {"type": "object", "required": ["status"], "properties": {
                "status": {"type": "string", "description": PRIVATE, "default": PRIVATE,
                           "examples": [PRIVATE], "enum": [PRIVATE], "meta": {"note": PRIVATE}},
            }}},
        )
        tools = self.inventory({"tools": [entry]})
        self.assertEqual([t["name"] for t in tools], ["lookup"])
        schema = tools[0]["inputSchema"]
        self.assertEqual(schema["required"], ["filter"])
        nested = schema["properties"]["filter"]
        self.assertEqual(nested["required"], ["status"])
        self.assertEqual(nested["properties"]["status"]["type"], "string")

    def test_complete_pages_sorted_globally(self):
        tools = self.inventory([
            {"tools": [tool("zulu")], "nextCursor": PRIVATE},
            {"tools": [tool("alpha")]},
        ])
        self.assertEqual([t["name"] for t in tools], ["alpha", "zulu"])

    def test_incomplete_export_produces_no_partial_inventory(self):
        page = {"tools": [tool("alpha")], "nextCursor": PRIVATE}
        self.rejected(page)
        self.rejected([{"tools": [tool("zulu")], "nextCursor": "second"}, page])

    def test_duplicate_names_on_same_or_separate_pages(self):
        entry = tool(PRIVATE)
        self.rejected({"tools": [entry, entry]})
        self.rejected([{"tools": [entry], "nextCursor": "second"}, {"tools": [entry]}])

    def test_missing_schema_produces_no_partial_inventory(self):
        self.rejected({"tools": [tool("alpha"), {"name": PRIVATE}]})

    def test_invalid_input_never_echoes_payload(self):
        for payload in (
            '{"tools": ["' + PRIVATE + '"',
            {"jsonrpc": "2.0", "id": 1, "error": {"code": -32603, "message": PRIVATE}},
            {"tools": PRIVATE},
            {"tools": [{"name": PRIVATE, "inputSchema": "invalid"}]},
        ):
            with self.subTest(payload=payload):
                self.rejected(payload)


if __name__ == "__main__":
    unittest.main()

"""Exercise the inventory CLI with the official MCP SDK over loopback TLS."""
import asyncio
import importlib.util
import json
import logging
import os
from pathlib import Path
import runpy
import shutil
import socket
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
CLI = ROOT / "scripts" / "wetask_inventory.py"
BRIDGE = ROOT / "worker-python/app/agent/opencode_bridge.py"
MARKER = "local-test-marker"


class InventoryTransportTest(unittest.IsolatedAsyncioTestCase):
    async def run_cli(self, url, ca_file=""):
        cmd = await asyncio.create_subprocess_exec(
            sys.executable, str(CLI), "--live", stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            env={**os.environ, "WETASK_MCP_URL": url, "WETASK_MCP_TOKEN": MARKER,
                 "WETASK_MCP_CA_FILE": ca_file},
        )
        try:
            stdout, stderr = await asyncio.wait_for(cmd.communicate(), timeout=20)
        finally:
            if cmd.returncode is None:
                cmd.kill()
                await cmd.wait()
        self.assertNotIn(MARKER.encode(), stdout + stderr)
        return cmd.returncode, stdout, stderr

    async def test_refuse_http_and_inline_credentials(self):
        for url in ("http://localhost/mcp", f"https://{MARKER}@localhost/mcp",
                    f"https://localhost/mcp?token={MARKER}", f"https://localhost/mcp#{MARKER}"):
            code, out, err = await self.run_cli(url)
            self.assertEqual((code, out), (2, b""))
            self.assertIn(b"WETASK_MCP_URL", err)

    @unittest.skipUnless(importlib.util.find_spec("mcp") and shutil.which("openssl"),
                         "requires MCP SDK 2.1.x, uvicorn and openssl")
    async def test_tls_discovery_without_business_execution(self):
        self.addCleanup(logging.disable, logging.root.manager.disable)
        logging.disable(logging.CRITICAL)
        from mcp.server import MCPServer
        import uvicorn

        tools = runpy.run_path(str(BRIDGE))["mcp_tools"]
        server = MCPServer("Databuddy inventory verification")
        calls = []

        @server.tool(description=MARKER)
        def list_databuddy_tools() -> list[dict]:
            calls.append("list_databuddy_tools")
            return tools()

        app = server.streamable_http_app()
        requests = []

        async def audit(scope, receive, send):
            async def record():
                event = await receive()
                if scope.get("method") == "POST" and event.get("body"):
                    requests.append(json.loads(event["body"])["method"])
                return event
            if scope.get("method") == "POST":
                self.assertEqual(dict(scope["headers"]).get(b"authorization"), b"Bearer " + MARKER.encode())
            await app(scope, record, send)

        with tempfile.TemporaryDirectory() as d, socket.socket() as sock:
            cert, key = f"{d}/cert.pem", f"{d}/key.pem"
            await asyncio.to_thread(
                subprocess.run, ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                                 "-keyout", key, "-out", cert, "-days", "1", "-subj", "/CN=localhost",
                                 "-addext", "subjectAltName=IP:127.0.0.1"],
                check=True, capture_output=True, timeout=10,
            )
            sock.bind(("127.0.0.1", 0))
            url = f"https://127.0.0.1:{sock.getsockname()[1]}/mcp"
            service = uvicorn.Server(uvicorn.Config(audit, ssl_certfile=cert, ssl_keyfile=key,
                                                     log_level="error", ws="none"))
            task = asyncio.create_task(service.serve(sockets=[sock]))
            try:
                async with asyncio.timeout(10):
                    while not service.started:
                        if task.done():
                            await task
                            self.fail("MCP listener failed to start")
                        await asyncio.sleep(0.02)
                code, out, _ = await self.run_cli(url)
                self.assertEqual((code, out), (2, b""))
                self.assertFalse(requests)
                code, out, err = await self.run_cli(url, cert)
                self.assertEqual(code, 0, err)
                self.assertEqual([t["name"] for t in json.loads(out)["tools"]], ["list_databuddy_tools"])
                self.assertEqual(requests, ["initialize", "notifications/initialized", "tools/list"])
                self.assertFalse(calls)
            finally:
                service.should_exit = True
                await asyncio.wait_for(task, timeout=8)


if __name__ == "__main__":
    unittest.main()

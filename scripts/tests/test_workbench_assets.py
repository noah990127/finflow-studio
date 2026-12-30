import gzip
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest


CHECK = Path(__file__).resolve().parents[1] / "verify-workbench-assets.py"
TEAM = "/assets/TeamWorkbench-a_b.js"
ENTRIES = {
    "/": b'<script type="module" crossorigin src="/assets/index-x.js"></script>'
         b'<link rel="stylesheet" crossorigin href="/assets/index-y.css">',
    "/assets/index-x.js": b'["assets/TeamWorkbench-z.css"];import("./TeamWorkbench-a_b.js")',
    "/assets/index-y.css": b'body{}',
    TEAM: "当前没有部门或项目管理权限".encode(),
    "/assets/TeamWorkbench-z.css": b'.workload{}',
}


class AssetTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        (self.root / "assets").mkdir()
        for route, data in ENTRIES.items():
            (self.root / (route[1:] or "index.html")).write_bytes(data)
        self.routes = dict(ENTRIES)
        self.calls = []
        calls, routes = self.calls, self.routes

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                calls.append(self.path)
                body = routes.get(self.path)
                if body is None:
                    self.send_error(404)
                    return
                if body == b"redirect":
                    self.send_response(302)
                    self.send_header("Location", "/login?code=SENSITIVE")
                    self.end_headers()
                    return
                mime = "text/javascript" if self.path.endswith(".js") else "text/css"
                self.send_response(200)
                self.send_header("Content-Type", "text/html" if self.path == "/" else mime)
                if self.path.endswith(".js"):
                    body = gzip.compress(body)
                    self.send_header("Content-Encoding", "gzip")
                self.end_headers()
                self.wfile.write(body)

        server = HTTPServer(("127.0.0.1", 0), Handler)
        self.addCleanup(server.server_close)
        threading.Thread(target=server.serve_forever, args=(0.02,), daemon=True).start()
        self.addCleanup(server.shutdown)
        self.origin = f"http://127.0.0.1:{server.server_port}"

    def check(self, expected=1, origin=None):
        result = subprocess.run(
            [sys.executable, "-I", str(CHECK), "--dist", str(self.root), "--origin", origin or self.origin],
            capture_output=True, text=True, timeout=10,
        )
        output = result.stdout + result.stderr
        self.assertEqual(result.returncode, expected, output)
        for sensitive in ("SENSITIVE", "127.0.0.1", str(self.root), "Traceback"):
            self.assertNotIn(sensitive, output)
        return output

    def test_matches_exact_assets_including_gzip(self):
        self.assertEqual(self.check(0).count("PASS"), 5)
        self.assertEqual(self.calls, list(ENTRIES))

    def test_mixed_releases_login_page_and_missing_chunk(self):
        self.routes[TEAM] = ENTRIES[TEAM] + b"stale"
        self.assertIn("团队脚本内容不一致", self.check())
        del self.routes[TEAM]
        self.assertIn("404", self.check())
        self.routes["/"] = b"<html>SENSITIVE</html>"
        self.assertIn("首页内容不一致", self.check())

    def test_no_redirect_or_url_secrets(self):
        self.routes["/"] = b"redirect"
        self.assertIn("302", self.check())
        for origin in (self.origin + "?code=SENSITIVE", "https://SENSITIVE@example.invalid",
                       "http://example.invalid", self.origin + "/login"):
            self.check(origin=origin)
        self.assertEqual(self.calls, ["/"])

    def test_old_image_not_accepted_even_if_site_matches(self):
        self.routes[TEAM] = b"older team view"
        (self.root / TEAM[1:]).write_bytes(self.routes[TEAM])
        self.assertIn("缺少新版分工入口", self.check())
        self.assertFalse(self.calls)


if __name__ == "__main__":
    unittest.main()

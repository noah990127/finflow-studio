import gzip
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest


CHECK = Path(__file__).resolve().parents[1] / "verify-workbench-assets.py"
ENTRY = "/assets/index-x.js"
TEAM = "/assets/TeamWorkbench-a_b.js"
OLD_ENTRY = b'["assets/TeamWorkbench-z.css"];import("./TeamWorkbench-a_b.js")'
PREVIOUS_HOME = OLD_ENTRY + b';const props={"data-testid":"personal-home"}'
PREVIOUS_FOCUS = PREVIOUS_HOME + b';const focus={"data-testid":"personal-focus"}'
PREVIOUS_TEAM = b'const link={"data-testid":"today-workload-link"}'
ENTRIES = {
    "/": b'<script type="module" crossorigin src="/assets/index-x.js"></script>'
         b'<link rel="stylesheet" crossorigin href="/assets/index-y.css">',
    ENTRY: PREVIOUS_FOCUS + b';const work={"data-testid":"personal-work"}',
    "/assets/index-y.css": b'body{}',
    TEAM: PREVIOUS_TEAM + b';const tasks={"data-testid":"team-tasks-home"}',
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

    def test_old_personal_home_rejected_even_with_current_team_and_matching_site(self):
        # An unreferenced new bundle or a class name in the old entry cannot
        # establish that the employee actually loads the new home.
        (self.root / "assets/index-new.js").write_bytes(ENTRIES[ENTRY])
        self.routes[ENTRY] = OLD_ENTRY + b';const props={class:"personal-home"}'
        (self.root / ENTRY[1:]).write_bytes(self.routes[ENTRY])
        self.assertIn("缺少新版个人首页", self.check())
        self.assertFalse(self.calls)

    def test_mixed_personal_home_assets(self):
        self.routes[ENTRY] = OLD_ENTRY
        self.assertIn("入口脚本内容不一致", self.check())
        self.routes[ENTRY] = ENTRIES[ENTRY]
        self.routes["/assets/index-y.css"] = b".old{}"
        self.assertIn("入口样式内容不一致", self.check())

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
        self.routes[TEAM] = "当前没有部门或项目管理权限".encode()
        (self.root / TEAM[1:]).write_bytes(self.routes[TEAM])
        self.assertIn("缺少新版分工入口", self.check())
        self.assertFalse(self.calls)

    def test_previous_personal_home_without_focus_rejected_even_if_site_matches(self):
        self.routes[ENTRY] = PREVIOUS_HOME
        (self.root / ENTRY[1:]).write_bytes(self.routes[ENTRY])
        self.assertIn("缺少新版个人首页", self.check())
        self.assertFalse(self.calls)

    def test_previous_focus_without_personal_work_rejected_even_if_site_matches(self):
        self.routes[ENTRY] = PREVIOUS_FOCUS
        (self.root / ENTRY[1:]).write_bytes(self.routes[ENTRY])
        self.assertIn("缺少新版个人首页", self.check())
        self.assertFalse(self.calls)

    def test_manager_link_without_member_tasks_rejected_even_if_site_matches(self):
        self.routes[TEAM] = PREVIOUS_TEAM
        (self.root / TEAM[1:]).write_bytes(self.routes[TEAM])
        self.assertIn("缺少新版团队任务", self.check())
        self.assertFalse(self.calls)

    def test_member_tasks_without_manager_link_rejected_even_if_site_matches(self):
        self.routes[TEAM] = b'const tasks={"data-testid":"team-tasks-home"}'
        (self.root / TEAM[1:]).write_bytes(self.routes[TEAM])
        self.assertIn("缺少新版分工入口", self.check())
        self.assertFalse(self.calls)


if __name__ == "__main__":
    unittest.main()

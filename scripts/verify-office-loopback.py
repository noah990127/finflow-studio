"""Test only. Relay ONLYOFFICE content fetches and save callbacks between two loopbacks.

Run in a separate terminal during verify-office-collaboration.py and verify-office-formats.py.
The isolated Document Server is named studio-office-qa, labelled studio.office.qa=true.
No host listener, host networking, shell, arbitrary URL forwarding or ticket logging.
"""
import base64
import http.client
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path
import re
import subprocess
import sys


PORT = 18981
LIMIT = 4 * 1024 * 1024
CONTAINER = "studio-office-qa"


def allowed(method, path):
    # The resource toolbar also opens a read-only preview before inviting colleagues.
    if method == "GET" and len(path) < 4096 and re.fullmatch(
            r"/api/office/files/[0-9a-f-]{36}/content\?version=[0-9]+&token=[a-zA-Z0-9._-]+", path):
        return True
    op = {"GET": "content", "POST": "callback"}.get(method)
    return (op and len(path) < 4096 and re.fullmatch(
        r"/api/office/collaboration/[0-9a-f-]{36}/" + op + r"\?ticket=[a-zA-Z0-9._-]+", path))


class Bridge(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        if not allowed(self.command, self.path):
            return self.send_error(404)
        self.connection.settimeout(75)
        length = int(self.headers.get("Content-Length", 0))
        if length < 0 or length > LIMIT:
            return self.send_error(413)
        packet = [self.command, self.path, self.headers.get("AuthorizationJwt"),
                  base64.b64encode(self.rfile.read(length)).decode()]
        print(json.dumps(packet), flush=True)
        status, kind, content = json.loads(sys.stdin.readline())
        data = base64.b64decode(content)
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_POST = do_GET


def forward(packet):
    method, path, proof, body = json.loads(packet)
    if not allowed(method, path):
        return [403, "text/plain", ""]
    headers = {"Content-Type": "application/json"}
    if proof:
        headers["AuthorizationJwt"] = proof
    connection = http.client.HTTPConnection("127.0.0.1", PORT, timeout=70)
    try:
        connection.request(method, path, body=base64.b64decode(body, validate=True), headers=headers)
        resp = connection.getresponse()
        payload = resp.read(LIMIT + 1)
        if len(payload) > LIMIT:
            return [413, "text/plain", ""]
        return [resp.status, resp.getheader("Content-Type", "application/octet-stream"),
                base64.b64encode(payload).decode()]
    except (OSError, http.client.HTTPException):
        return [502, "text/plain", ""]
    finally:
        connection.close()


def run(container_id):
    with subprocess.Popen(["docker", "exec", "-i", "-u", "nobody", container_id, "python3", "-I", "-B", "-c",
                           Path(__file__).read_text(), "inside"], text=True, stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE) as tunnel:
        if tunnel.stdout.readline().strip() != "ready":
            raise SystemExit("Test container loopback did not start")
        print("Ready for the Office tests on loopback port", PORT, flush=True)
        for line in tunnel.stdout:
            tunnel.stdin.write(json.dumps(forward(line)) + "\n")
            tunnel.stdin.flush()


if __name__ == "__main__":
    if sys.argv[1:] == ["inside"]:
        with HTTPServer(("127.0.0.1", PORT), Bridge) as server:
            print("ready", flush=True)
            server.serve_forever()
    else:
        info, = json.loads(subprocess.check_output(["docker", "container", "inspect", CONTAINER]))
        ports = info["NetworkSettings"]["Ports"]
        if ((info["Config"]["Labels"] or {}).get("studio.office.qa") != "true"
                or ports.get("80/tcp") != [{"HostIp": "127.0.0.1", "HostPort": "18982"}]):
            raise SystemExit("Use the isolated Document Server in docs/teamops-workbench-round4.md")
        run(info["Id"])

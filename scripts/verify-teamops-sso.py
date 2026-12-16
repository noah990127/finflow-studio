"""Verify OIDC from the real Studio login page on loopback HTTPS.

Requires a packaged JAR, Vue dist, Java 21 + keytool, OpenSSL, Python 3.11+,
cryptography and Playwright Chromium. The disposable test issuer only exercises
the protocol. This script does not access the corporate IdP or a vendor CLI.
"""
import argparse
from base64 import b64encode, urlsafe_b64encode
from contextlib import contextmanager
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import runpy
import secrets
import socket
import ssl
import subprocess
import tempfile
from threading import Thread
import time
from urllib.parse import parse_qs, urlencode, urlsplit

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
device = runpy.run_path(str(HERE / "verify-teamops-device.py"))


def b64(data):
    return urlsafe_b64encode(data).rstrip(b"=").decode()


def signed(key, issuer, nonce):
    now = int(time.time())
    claims = dict(iss=issuer, sub="subject-A", aud="studio", iat=now, exp=now+120, nonce=nonce)
    parts = [b64(json.dumps(item).encode()) for item in (dict(alg="RS256", typ="JWT"), claims)]
    body = ".".join(parts)
    return body + "." + b64(key.sign(body.encode(), padding.PKCS1v15(), hashes.SHA256()))


@contextmanager
def issuer(work, origin, external_identities=False):
    client_secret = secrets.token_urlsafe(32)
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    public = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    redirect = origin + "/api/auth/sso/callback"
    codes, callbacks, exchanges = {}, [], []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            url = urlsplit(self.path)
            q = parse_qs(url.query, strict_parsing=True)
            assert url.path == "/authorize" and q["response_type"] == ["code"]
            assert q["client_id"] == ["studio"] and q["scope"] == ["openid"]
            assert q["redirect_uri"] == [redirect] and q["code_challenge_method"] == ["S256"]
            assert not self.headers.get("Cookie")
            code = secrets.token_urlsafe(32)
            codes[code] = (q["code_challenge"][0], q["nonce"][0])
            callbacks.append(redirect+"?"+urlencode(dict(state=q["state"][0], code=code, iss=issuer_url)))
            self.send_response(303)
            self.send_header("Location", callbacks[-1])
            self.end_headers()

        def do_POST(self):
            assert self.path == "/token"
            auth = b64encode(("studio:"+client_secret).encode()).decode()
            assert self.headers["Authorization"] == "Basic "+auth
            q = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode(), strict_parsing=True)
            assert q["grant_type"] == ["authorization_code"] and q["redirect_uri"] == [redirect]
            exchanges.append(1)
            challenge, nonce = codes.pop(q["code"][0])
            assert b64(sha256(q["code_verifier"][0].encode()).digest()) == challenge
            payload = json.dumps(dict(id_token=signed(key, issuer_url, nonce), token_type="Bearer",
                                      access_token=secrets.token_urlsafe(16))).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    cert = work / "issuer.crt"
    private = work / "issuer.key"
    subprocess.run(["openssl", "req", "-new", "-newkey", "rsa:2048", "-x509", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost", "-keyout", private,
                    "-out", cert], check=True, stderr=subprocess.DEVNULL)
    pub = subprocess.check_output(["openssl", "pkey", "-in", private, "-pubout", "-outform", "DER"])
    pin = b64encode(sha256(pub).digest()).decode()
    trust = work / "issuer.p12"
    subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "test", "-keystore", trust,
                    "-storepass", "changeit", "-file", cert], check=True, stderr=subprocess.DEVNULL)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(cert, private)
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
        issuer_url = f"https://localhost:{server.server_port}"
        conf = dict(issuer=issuer_url, authorizationEndpoint=issuer_url+"/authorize",
                    tokenEndpoint=issuer_url+"/token", clientId="studio", clientSecret=client_secret,
                    publicKey=b64encode(public).decode(), redirectUri=redirect,
                    identities=[dict(subject="subject-A", username="member", adoptExisting=False)])
        if external_identities:
            roster = dict(version=1, issuer=issuer_url, clientId=conf["clientId"], identities=conf.pop("identities"))
            (work/"oidc-identities.json").write_text(json.dumps(roster))
        (work/"oidc.json").write_text(json.dumps(conf))
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield issuer_url, pin, callbacks, exchanges
        finally:
            server.shutdown()
            thread.join()


@contextmanager
def studio(work, args, port):
    env = {k: os.environ[k] for k in ("PATH", "LANG", "SYSTEMROOT") if k in os.environ}
    env.update(FINFLOW_AUTH_DEFAULT_PASSWORD=secrets.token_urlsafe(32),
               FINFLOW_AUTH_JWT_SECRET=secrets.token_hex(32), FINFLOW_AUTH_SECURE_COOKIE="true",
               FINFLOW_AUTH_SSO_FILE=str(work/"oidc.json"), WORKER_BASE_URL="http://127.0.0.1:1")
    if args.external_identities:
        env["FINFLOW_AUTH_SSO_IDENTITIES_FILE"] = str(work/"oidc-identities.json")
    command = [args.java, "-Djavax.net.ssl.trustStore="+str(work/"issuer.p12"),
               "-Djavax.net.ssl.trustStorePassword=changeit", "-jar", str(args.jar.resolve()),
               "--server.address=127.0.0.1", "--server.port="+str(port)]
    log = work/"spring.log"
    with log.open("wb") as stream:
        process = subprocess.Popen(command, cwd=work, env=env, stdout=stream, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic()+100
            while process.poll() is None and time.monotonic() < deadline:
                if "Started FinBtpStudioApplication" in log.read_text(errors="replace"):
                    yield
                    return
                time.sleep(0.2)
            raise RuntimeError("Spring application did not start")
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def verify(browser, origin, dist, idp, width):
    provider, _, callbacks, exchanges = idp

    def serve(route):
        url = urlsplit(route.request.url)
        host = url.scheme + "://" + url.netloc
        if host == provider or (host == origin and url.path.startswith("/api/")):
            return route.continue_()
        asset = (dist / (url.path.lstrip("/") or "index.html")).resolve()
        if host == origin and asset.is_relative_to(dist) and asset.is_file():
            return route.fulfill(path=asset)
        return route.abort()

    with browser.new_context(base_url=origin, viewport=dict(width=width, height=820),
                             locale="zh-CN", service_workers="block") as context:
        context.route("**/*", serve)
        page = context.new_page()
        page.set_default_timeout(25000)
        page.goto("/")
        button = page.get_by_role("button", name="公司账号登录")
        expect(button).to_be_visible(timeout=20000)
        expect(page.locator('input[type="password"]')).to_have_count(0)
        switch = page.get_by_role("button", name="使用工作台本地账号")
        switch.click()
        expect(page.get_by_label("工作台本地密码")).to_be_visible()
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        page.get_by_role("button", name="收起本地登录").click()
        count = len(exchanges)
        button.focus()
        page.keyboard.press("Enter")
        page.wait_for_url(origin+"/#/")
        assert page.request.get("/api/auth/me").json() == dict(username="member", admin=False, enterprise=True)
        assert page.request.get("/api/auth/accounts").status == 403
        assert len(exchanges) == count + 1
        assert page.request.post("/api/auth/logout").ok
        replay = page.request.get(callbacks[-1], max_redirects=0)
        assert replay.status == 303 and replay.headers["location"] == "/#/sso-error"
        assert len(exchanges) == count + 1 and page.request.get("/api/auth/me").status == 401
        print(f"PASS {width}px login, PKCE, exact account, independent admin scope, logout and replay rejection")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=device["web"]["helpers"]["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--external-identities", action="store_true",
                        help="Load the v1 identity roster outside the OIDC client settings")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist/"index.html").is_file():
        parser.error("Build Java and Vue first, and run Python without -O")
    with tempfile.TemporaryDirectory(prefix="studio-sso-") as tmp:
        work = Path(tmp).resolve()
        with socket.socket() as sock:
            sock.bind(("127.0.0.1",0))
            port = sock.getsockname()[1]
        origin = f"https://127.0.0.1:{port}"
        cert, pin = device["configure"](work,None)
        os.environ["NODE_EXTRA_CA_CERTS"] = str(cert)
        with issuer(work,origin,args.external_identities) as idp, studio(work,args,port), sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium,
                    args=["--ignore-certificate-errors-spki-list="+pin+","+idp[1]]) as browser:
                for width in (360,1360):
                    verify(browser,origin,args.dist.resolve(),idp,width)


if __name__ == "__main__":
    main()

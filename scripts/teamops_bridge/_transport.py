"""The only network peer is the deployment-approved TeamOps origin."""
import http.client
import json
import os
import re
import ssl
from pathlib import Path
from urllib.parse import urlsplit

MAX_BYTES = 1024 * 1024
TIMEOUT_SECONDS = 15


class BridgeError(Exception):
    """Safe to log. Never attach exception bodies, provider errors, or HTTP reason phrases."""

    def __init__(self, message: str, status: int | None = None):
        super().__init__(message)
        self.status = status


def _object(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate JSON key")
    return result


def _invalid_number(_):
    raise ValueError("non-finite JSON number")


def _token():
    token = os.getenv("TEAMOPS_BRIDGE_TOKEN", "")
    if path := os.getenv("TEAMOPS_BRIDGE_TOKEN_FILE"):
        if token:
            raise BridgeError("桥接令牌只能有一个来源。")
        try:
            file = Path(path)
            if not file.is_absolute() or not file.is_file():
                raise ValueError()
            with file.open("rb") as stream:
                token = stream.read(515).decode("ascii").removesuffix("\n").removesuffix("\r")
        except (OSError, ValueError):
            raise BridgeError("请检查 TEAMOPS_BRIDGE_TOKEN_FILE。") from None
    if len(token) > 512 or not re.fullmatch(r"[A-Za-z0-9._~+/-]{32,512}=*", token):
        raise BridgeError("请检查 TEAMOPS_BRIDGE_TOKEN 或令牌文件。")
    return token


class Transport:
    def __init__(self):
        from ._desktop_boundary import enforce
        try:
            enforce()
        except RuntimeError as exc:
            raise BridgeError(str(exc)) from None
        origin = os.getenv("TEAMOPS_BRIDGE_URL", "")
        self.provider = os.getenv("TEAMOPS_BRIDGE_PROVIDER", "")
        tenant = os.getenv("TEAMOPS_BRIDGE_TENANT", "")
        self.tenant = tenant
        if self.provider not in ("outlook", "welink", "wetask"):
            raise BridgeError("请检查 TEAMOPS_BRIDGE_PROVIDER。")
        if tenant == "personal" and self.provider != "wetask":
            raise BridgeError("个人通道仅支持 WeTask 身份核验和个人待办。")
        if not re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9._-]{0,159}", tenant):
            raise BridgeError("请检查 TEAMOPS_BRIDGE_TENANT。")
        token = _token()
        try:
            if not re.fullmatch(r"https://(?:[A-Za-z0-9._-]+|\[[A-Fa-f0-9:]+\])(?::[0-9]{1,5})?/?", origin):
                raise ValueError()
            url = urlsplit(origin)
            if not url.hostname or url.port == 0:
                raise ValueError()
            self._host, self._port = url.hostname, url.port
        except ValueError:
            raise BridgeError("TEAMOPS_BRIDGE_URL 仅允许 HTTPS 主机和可选端口。") from None
        try:
            # PROTOCOL_TLS_CLIENT checks the certificate chain and hostname. Do not
            # inherit SSLKEYLOGFILE from a debugging shell.
            self._tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            if ca_file := os.getenv("TEAMOPS_BRIDGE_CA_FILE"):
                self._tls.load_verify_locations(cafile=ca_file)
            else:
                self._tls.load_default_certs()
        except (ValueError, OSError):
            raise BridgeError("请检查 TEAMOPS_BRIDGE_CA_FILE 或系统证书。") from None
        self._prefix = f"/internal/teamops/{tenant}/{self.provider}/"
        self._authorization = "Bearer " + token

    def request(self, route: str, data: dict | None = None) -> dict:
        if self.tenant == "personal":
            allowed = ("ready",) if data is None else ("account/claim", "account/receipt", "todos/claim", "todos/receipt")
            if route not in allowed:
                raise BridgeError("个人通道仅支持 WeTask 身份核验和个人待办。")
        headers = {"Authorization": self._authorization, "Accept": "application/json"}
        body = None
        if data is not None:
            try:
                body = json.dumps(data, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode()
            except (TypeError, ValueError, RecursionError):
                raise BridgeError("请求必须是有效的 UTF-8 JSON。") from None
            if len(body) > MAX_BYTES:
                raise BridgeError("请求超过 1 MiB。")
            headers["Content-Type"] = "application/json"
        # http.client deliberately bypasses HTTP(S)_PROXY, .netrc and redirect handlers.
        conn = http.client.HTTPSConnection(self._host, self._port, timeout=TIMEOUT_SECONDS, context=self._tls)
        conn.set_debuglevel(0)
        try:
            conn.request("GET" if data is None else "POST", self._prefix + route, body, headers)
            with conn.getresponse() as response:
                if response.status != 200:
                    raise BridgeError(f"TeamOps 请求失败（HTTP {response.status}）。", response.status)
                if (response.headers.get_content_type() != "application/json"
                        or response.getheader("Content-Encoding", "identity") != "identity"):
                    raise BridgeError("TeamOps 响应类型错误。")
                expected = response.length
                if expected is not None and expected > MAX_BYTES:
                    raise BridgeError("TeamOps 响应超过 1 MiB。")
                raw = response.read(MAX_BYTES + 1)
                if len(raw) > MAX_BYTES or (expected is not None and len(raw) != expected):
                    raise BridgeError("TeamOps 响应过大或不完整。")
                result = json.loads(raw.decode(), object_pairs_hook=_object, parse_constant=_invalid_number)
                if not isinstance(result, dict):
                    raise BridgeError("TeamOps 响应格式错误。")
                return result
        except ssl.SSLError:
            raise BridgeError("TeamOps TLS 连接失败。") from None
        except (OSError, http.client.HTTPException, ValueError, RecursionError, OverflowError):
            raise BridgeError("TeamOps 连接中断或响应无效，请核对处理结果。") from None
        finally:
            conn.close()

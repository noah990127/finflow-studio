"""Compare one employee-facing web origin with an exported Vite production image.

Read-only. No credentials, cookies, redirects, or API calls. Never log URLs,
filesystem paths, response contents or exception strings from the environment.
"""
import argparse
import gzip
import hashlib
import http.client
import re
import sys
import zlib
from pathlib import Path
from urllib.parse import urlsplit


class Invalid(Exception):
    pass


def endpoint(origin):
    url = urlsplit(origin)
    if (not url.hostname or url.username is not None or url.path not in ("", "/")
            or any(c in origin for c in "?#\\") or any(ord(c) <= 32 for c in origin)
            or url.port == 0):
        raise Invalid("请只提供员工入口的 HTTPS 源，不含账号、路径、参数或片段")
    if url.scheme == "https":
        return http.client.HTTPSConnection, url.hostname, url.port
    if url.scheme == "http" and url.hostname in ("localhost", "127.0.0.1", "::1"):
        return http.client.HTTPConnection, url.hostname, url.port
    raise Invalid("只有本机回环地址允许 HTTP")


def unique(pattern, text):
    names = set(re.findall(pattern, text))
    if len(names) != 1:
        raise Invalid("未找到唯一的工作台资源引用，请核对 Vite 构建及导出目录")
    return names.pop()


def assets(dist):
    index = (dist / "index.html").read_bytes()
    html = index.decode()
    js = unique(r'<script\s+type="module"[^>]*\bsrc="/assets/(index-[\w-]+\.js)"', html)
    css = unique(r'<link\s+rel="stylesheet"[^>]*\bhref="/assets/(index-[\w-]+\.css)"', html)
    entry = (dist / "assets" / js).read_bytes()
    code = entry.decode()
    # App.vue imports ProjectWorkbench eagerly. Check the entry selected by
    # index.html, never a leftover chunk from another release in the directory.
    if not all(re.search(rf"""["']data-testid["']\s*:\s*["']{marker}["']""", code)
               for marker in ("personal-home", "personal-focus", "personal-work")):
        raise Invalid("镜像中的入口脚本缺少新版个人首页，请检查构建版本")
    team = unique(r'import\("\./(TeamWorkbench-[\w-]+\.js)"\)', code)
    style = unique(r'"assets/(TeamWorkbench-[\w-]+\.css)"', code)
    panel = (dist / "assets" / team).read_bytes()
    # Check the two roles independently. A manager-only smoke test can miss
    # a matching but outdated image that still opens a second personal queue.
    if not re.search(rb"""["']data-testid["']\s*:\s*["']today-workload-link["']""", panel):
        raise Invalid("镜像中的团队模块缺少新版分工入口，请检查构建版本")
    if not re.search(rb"""["']data-testid["']\s*:\s*["']team-tasks-home["']""", panel):
        raise Invalid("镜像中的团队模块缺少新版团队任务，请检查构建版本")
    return [
        ("首页", "/", index, ("text/html",)),
        ("入口脚本", "/assets/" + js, entry, ("text/javascript", "application/javascript")),
        ("入口样式", "/assets/" + css, (dist / "assets" / css).read_bytes(), ("text/css",)),
        ("团队脚本", "/assets/" + team, panel, ("text/javascript", "application/javascript")),
        ("团队样式", "/assets/" + style, (dist / "assets" / style).read_bytes(), ("text/css",)),
    ]


def verify(origin, dist):
    connection, host, port = endpoint(origin)
    for label, path, expected, types in assets(dist):
        client = connection(host, port, timeout=15)
        try:
            client.request("GET", path, headers={"Accept-Encoding": "gzip, identity"})
            with client.getresponse() as response:
                if response.status != 200:
                    raise Invalid(f"{label}返回 HTTP {response.status}，不跟随跳转，请核对入口与网关")
                if response.headers.get_content_type() not in types:
                    raise Invalid(f"{label}类型不符，请检查登录页或网关回退")
                encoding = response.getheader("Content-Encoding", "identity").lower()
                if encoding not in ("gzip", "identity"):
                    raise Invalid(f"{label}使用了不支持的压缩方式")
                stream = gzip.GzipFile(fileobj=response) if encoding == "gzip" else response
                actual = stream.read(len(expected) + 1)
                digest = hashlib.sha256(expected).hexdigest()
                if not expected or hashlib.sha256(actual).hexdigest() != digest:
                    raise Invalid(f"{label}内容不一致，请核对运行副本、缓存和网关改写")
                print(f"PASS {label} SHA256 {digest}")
        finally:
            client.close()


def main():
    parser = argparse.ArgumentParser(description="核对线上员工入口与运行镜像的个人首页和团队工作台静态文件")
    parser.add_argument("--origin", required=True, help="员工入口 HTTPS 源，仅回环测试可用 HTTP")
    parser.add_argument("--dist", required=True, type=Path, help="从运行镜像导出的网页根目录")
    args = parser.parse_args()
    try:
        verify(args.origin, args.dist)
    except Invalid as exc:
        print("FAIL", exc, file=sys.stderr)
        return 1
    except (OSError, EOFError, http.client.HTTPException, ValueError, zlib.error):
        print("FAIL 无法读取或解码资源，请检查目录、站点地址、网络和证书", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Read-only WeTask MCP onboarding. No model, business tools or application credentials."""
from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
from pathlib import Path
import re
import ssl
import sys
from urllib.parse import urlsplit

MAX_BYTES = 8 * 1024 * 1024
MAX_PAGES = 100
MAX_TOOLS = 2000
TYPES = {"object", "array", "string", "boolean", "number", "integer", "null"}


class InvalidInventory(ValueError):
    """Messages must be safe to display, even with untrusted server responses."""


def check(ok, reason="清单格式错误，请使用完整的 tools/list 响应。"):
    if not ok:
        raise InvalidInventory(reason)


def identifier(name):
    check(isinstance(name, str) and re.fullmatch(r"[\w.:-]{1,128}", name),
          "存在无法安全导出的工具名或字段名，请在内网核查。")
    return name


def shape(schema, depth=0):
    """Keep a structural projection only. Never copy free text, defaults or examples."""
    check(depth <= 16 and isinstance(schema, dict))
    result = {}
    kind = schema.get("type")
    if kind is not None:
        kinds = kind if isinstance(kind, list) else [kind]
        check(kinds and all(isinstance(k, str) and k in TYPES for k in kinds))
        result["type"] = kind
    if "properties" in schema:
        fields = schema["properties"]
        check(isinstance(fields, dict))
        result["properties"] = {identifier(k): shape(v, depth + 1) for k, v in fields.items()}
    if "required" in schema or kind == "object":
        required = schema.get("required", [])
        check(isinstance(required, list))
        result["required"] = sorted(identifier(k) for k in required)
    if "items" in schema and isinstance(schema["items"], dict):
        result["items"] = shape(schema["items"], depth + 1)
    for key in ("oneOf", "anyOf", "allOf"):
        if key in schema:
            check(isinstance(schema[key], list))
            result[key] = [shape(v, depth + 1) for v in schema[key]]
    if "$ref" in schema:
        result["unresolvedReference"] = True
    return result


def page_result(page):
    check(isinstance(page, dict) and "error" not in page)
    result = page.get("result", page)
    check(isinstance(result, dict) and isinstance(result.get("tools"), list))
    return result


def inventory(pages):
    check(0 < len(pages) <= MAX_PAGES)
    tools = {}
    cursors = set()
    for i, page in enumerate(pages):
        result = page_result(page)
        cursor = result.get("nextCursor")
        check((i + 1 == len(pages)) == (cursor is None),
              "分页不完整或顺序错误，请提供所有页，最后一页不能有后续游标。")
        if cursor is not None:
            check(isinstance(cursor, str) and cursor and cursor not in cursors, "游标无效或重复。")
            cursors.add(cursor)
        for raw in result["tools"]:
            check(isinstance(raw, dict))
            name = identifier(raw.get("name"))
            check(name not in tools, "工具名重复，请核对服务和分页。")
            check(len(tools) < MAX_TOOLS, "工具数超出安全上限。")
            tool = {"name": name}
            for key in ("inputSchema", "outputSchema"):
                if key == "outputSchema" and raw.get(key) is None:
                    continue
                schema = raw.get(key)
                check(isinstance(schema, dict) and schema.get("type") == "object")
                tool[key] = shape(schema)
            hints = raw.get("annotations")
            if isinstance(hints, dict):
                for flag in ("readOnlyHint", "destructiveHint", "idempotentHint"):
                    if type(hints.get(flag)) is bool:
                        tool[flag] = hints[flag]
            tools[name] = tool
    return {"toolCount": len(tools), "tools": [tools[k] for k in sorted(tools)]}


def from_file(path):
    with Path(path).open("rb") as stream:
        data = stream.read(MAX_BYTES + 1)
    check(len(data) <= MAX_BYTES, "清单超过 8 MiB。")
    pages = json.loads(data)
    return inventory(pages if isinstance(pages, list) else [pages])


def endpoint():
    url = os.getenv("WETASK_MCP_URL", "")
    parts = urlsplit(url)
    check(parts.scheme == "https" and parts.hostname and parts.username is None
          and not parts.query and not parts.fragment and "\\" not in url
          and not re.search(r"[\x00-\x20\x7f]", url),
          "请配置获准的 HTTPS WETASK_MCP_URL，不能含账号、查询参数或片段。")
    return url


async def list_pages(session):
    from mcp import types

    hello = await session.initialize()
    check(hello.capabilities.tools is not None, "服务未声明 tools 能力。")
    pages, cursors = [], set()
    cursor, size, count = None, 0, 0
    for _ in range(MAX_PAGES):
        params = types.PaginatedRequestParams(cursor=cursor) if cursor is not None else None
        response = await session.list_tools(params=params)
        page = response.model_dump(mode="json", by_alias=True, exclude_none=True)
        size += len(json.dumps(page, ensure_ascii=False).encode())
        count += len(page["tools"])
        check(size <= MAX_BYTES and count <= MAX_TOOLS, "服务返回的工具清单过大。")
        pages.append(page)
        cursor = page.get("nextCursor")
        if cursor is None:
            return inventory(pages)
        check(isinstance(cursor, str) and cursor and cursor not in cursors, "游标无效或重复。")
        cursors.add(cursor)
    raise InvalidInventory("分页超出安全上限。")


async def from_service():
    url = endpoint()
    try:
        import httpx2
        from mcp import ClientSession
        from mcp.client.streamable_http import streamable_http_client
    except ImportError:
        raise InvalidInventory("在线模式需要 MCP Python SDK 2.1.x，请参考接入文档。") from None

    headers = {}
    if token := os.environ.get("WETASK_MCP_TOKEN"):
        headers["Authorization"] = "Bearer " + token
    context = ssl.create_default_context(cafile=os.getenv("WETASK_MCP_CA_FILE") or None)
    async with asyncio.timeout(45):
        async with httpx2.AsyncClient(headers=headers, verify=context, follow_redirects=False,
                                      trust_env=False, timeout=15) as client:
            async with streamable_http_client(url, http_client=client) as (reader, writer):
                async with ClientSession(reader, writer) as session:
                    return await list_pages(session)


def main():
    parser = argparse.ArgumentParser(description="导出 WeTask MCP 工具名和字段结构，不调用业务工具。")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--file", metavar="PATH", help="离线读取已有的 tools/list JSON 文件")
    mode.add_argument("--live", action="store_true", help="仅连接管理员指定的 WETASK_MCP_URL")
    args = parser.parse_args()
    # Transport exceptions, URLs and server-supplied log messages must not enter the report.
    logging.disable(logging.CRITICAL)
    try:
        result = asyncio.run(from_service()) if args.live else from_file(args.file)
        report = json.dumps(result, indent=2, ensure_ascii=False, sort_keys=True)
        if args.live and (token := os.getenv("WETASK_MCP_TOKEN")):
            check(token not in report, "工具清单疑似含授权信息，已停止导出。")
        print(report)
    except InvalidInventory as exc:
        print(str(exc), file=sys.stderr)
        return 2
    except Exception:
        error = ("未能取得完整清单，请在内网检查地址、TLS 证书、授权和 Streamable HTTP 支持。"
                 if args.live else "读取失败，请检查文件及 JSON 格式。")
        print(error, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())

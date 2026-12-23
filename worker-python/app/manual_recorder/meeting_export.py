"""Repeat a demonstrated, read-only transcript export with a new meeting URL."""
import asyncio
import base64
import hashlib
import re
from urllib.parse import urlsplit
from fastapi import HTTPException
from pydantic import BaseModel
from . import downloads
from .engine import persist, replay
from .program import canonical_url, hash_program, origin


class MeetingExport(BaseModel):
    project: str
    url: str
    record: str = ""
    demo: bool = False


def route_key(url):
    parts = urlsplit(canonical_url(url))
    return origin(url), parts.path, parts.fragment.partition("?")[0]


def check_program(p, url):
    if not p or p.get("version") != 3 or p.get("hash") != hash_program(p):
        raise ValueError("示范不完整")
    steps = p["steps"]
    if (p.get("parameters") or p.get("submitStep") or not 2 <= len(steps) <= 12
            or steps[0]["action"] != "goto" or route_key(steps[0]["args"][0]) != route_key(url)
            or origin(p["entry"]) != origin(url)):
        raise ValueError("请在会议详情页直接示范导出")
    for index, step in enumerate(steps[1:], 1):
        if (step["action"] != "click" or step.get("submitKind") or step.get("manualAfter")
                or step.get("iconPoint") or re.search(r"\.(nth|first|last)\b", step["targetSource"])
                or bool(step.get("download")) != (index == len(steps)-1)):
            raise ValueError("仅支持直接点击并下载一份口水稿")
    if steps[-1]["download"]["mode"] != "event":
        raise ValueError("请使用网站的文件导出功能")


def read_file(batch):
    items = downloads.items(batch)
    if len(items) != 1:
        raise ValueError("请只导出一份会议原稿")
    item = items[0]
    path = batch / (item["id"]+".bin")
    if not 0 < path.stat().st_size <= 10*1024*1024:
        raise ValueError("原稿为空或超过 10 MB")
    return {"name": item["name"], "content": base64.b64encode(path.read_bytes()).decode("ascii")}


def install(app, root, records, folder):
    busy = set()

    @app.post("/api/lab/meeting-export")
    async def export(body: MeetingExport):
        try:
            url = canonical_url(body.url)
            key = hashlib.sha256(repr((body.project, route_key(url))).encode()).hexdigest()
            path = root / "meeting-presets" / (key+".json")
            binding = {"workflowId": "meetings-"+body.project, "stepId": "export"}
            if body.record:
                record = records.get(body.record)
                if (not record or record.get("binding") != binding or record.get("pageDecision") != "accept"
                        or record["url"] != url or not record.get("guidedTask")):
                    raise ValueError("示范已失效，请重新打开会议")
                result = read_file(downloads.current_batch(folder(record)))
                try:
                    p = record.get("program")
                    check_program(p, url)
                    if canonical_url(p["steps"][0]["args"][0]) != url:
                        raise ValueError("示范页面地址与会议不一致")
                except ValueError as exc:
                    return dict(result, warning=str(exc))
                persist(path, {"record": record["id"], "hash": p["hash"]})
                return result
            if body.demo or not path.exists():
                return {"demo": True}
            import json
            ref = json.loads(path.read_text())
            record = records.get(ref["record"])
            if not record or record.get("binding") != binding or (record.get("program") or {}).get("hash") != ref["hash"]:
                return {"demo": True}
            check_program(record["program"], url)
            if key in busy or record["status"] != "DRAFT":
                raise ValueError("导出窗口正在使用，请稍后继续")
            busy.add(key)
            try:
                base = folder(record)
                batch = downloads.new_batch(base)
                receipt = await asyncio.wait_for(replay(record["program"], {}, {}, base/"profile", lambda _: None,
                                                       headless=True, meeting_entry=url), timeout=75)
                if receipt["status"] != "AWAITING_BUSINESS_REVIEW":
                    raise ValueError("未能完成导出，请重新示范或补交原稿")
                return read_file(batch)
            finally:
                busy.discard(key)
        except ValueError as exc:
            raise HTTPException(400, str(exc)) from exc
        except Exception as exc:
            raise HTTPException(409, "无法导出，请重新示范登录或手动上传原稿") from exc

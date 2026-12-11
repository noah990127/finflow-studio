"""Durable files from browser download events. Browser filenames are display metadata only."""
import base64
import json
import os
import re
import uuid
from pathlib import Path
from urllib.parse import urlsplit, unquote

MAX_BYTES = 50 * 1024 * 1024
MAX_COUNT = 20


def new_batch(folder):
    key = str(uuid.uuid4())
    marker = folder / "download-batch"
    temp = marker.with_suffix(".tmp")
    temp.write_text(key)
    temp.replace(marker)
    return folder / "downloads" / key


def current_batch(folder):
    marker = folder / "download-batch"
    if not marker.is_file():
        return None
    return folder / "downloads" / str(uuid.UUID(marker.read_text().strip()))


def items(batch):
    if not batch or not batch.is_dir():
        return []
    return [json.loads(path.read_text()) for path in sorted(batch.glob("*.json"))]


def clean_name(value):
    name = re.sub(r'[\x00-\x1f\x7f/\\:\u202a-\u202e\u2066-\u2069]', '_', str(value)).strip(' .')[:180]
    return name or "download"


def reserve(batch):
    batch.mkdir(parents=True, exist_ok=True, mode=0o700)
    if sum(1 for _ in batch.glob("*.bin")) >= MAX_COUNT:
        raise ValueError("本次下载超过 20 个文件")
    path = batch / (str(uuid.uuid4()) + ".bin")
    path.touch(mode=0o600, exist_ok=False)
    return path


def complete(path, name):
    size = path.stat().st_size
    if not 0 < size <= MAX_BYTES:
        raise ValueError("下载文件为空或超过 50 MB")
    path.chmod(0o600)
    item = {"id": path.stem, "name": clean_name(name), "size": size}
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(item, ensure_ascii=False))
    os.replace(tmp, path.with_suffix(".json"))
    return item


async def save_download(batch, download):
    path = reserve(batch)
    try:
        original = await download.path()
        if not original or not 0 < original.stat().st_size <= MAX_BYTES:
            raise ValueError("下载文件为空或超过 50 MB")
        await download.save_as(path)
        return complete(path, download.suggested_filename)
    except BaseException:
        path.unlink(missing_ok=True)
        raise


async def save_image(batch, page, locator, fallback):
    # Read the browser's already-loaded resource, including CDN images. No refetch
    # with process credentials and no context-menu automation.
    info = await locator.evaluate("""el => el instanceof HTMLImageElement && el.complete && el.naturalWidth
        ? {url:el.currentSrc, doc:el.ownerDocument.URL} : null""")
    if not info:
        raise ValueError("本轮定位到的元素没有已加载的图片")
    url = info["url"]
    scheme = urlsplit(url).scheme
    if scheme in {"blob", "data"}:
        payload = await locator.evaluate("""async (el,limit) => {
            const blob = await (await fetch(el.currentSrc)).blob();
            if (!blob.type.startsWith('image/') || blob.size > limit) return null;
            return await new Promise((yes,no)=>{const r=new FileReader(); r.onload=()=>yes(r.result.split(',')[1]);r.onerror=no;r.readAsDataURL(blob)});
        }""", MAX_BYTES)
    elif scheme in {"https", "http"}:
        session = await page.context.new_cdp_session(page)
        try:
            await session.send("Page.enable")
            tree = (await session.send("Page.getResourceTree"))["frameTree"]
            nodes = [tree]
            matches = []
            while nodes:
                node = nodes.pop()
                nodes.extend(node.get("childFrames", []))
                if node["frame"]["url"] == info["doc"]:
                    matches.extend(node["frame"]["id"] for res in node["resources"] if
                                   res["url"] == url and res["type"] == "Image" and res.get("contentSize", 0) <= MAX_BYTES)
            if len(matches) != 1:
                raise ValueError("浏览器缓存中无法唯一确认本轮图片")
            data = await session.send("Page.getResourceContent", {"frameId": matches[0], "url": url})
            payload = data["content"] if data["base64Encoded"] else base64.b64encode(data["content"].encode()).decode()
        finally:
            await session.detach()
    else:
        raise ValueError("网页图片地址无法导出")
    if not payload or len(payload) > 4 * ((MAX_BYTES + 2) // 3):
        raise ValueError("图片为空或超过 50 MB")
    path = reserve(batch)
    try:
        path.write_bytes(base64.b64decode(payload, validate=True))
        name = Path(unquote(urlsplit(url).path)).name if scheme in {"https", "http"} else ""
        return complete(path, name if "." in name else fallback)
    except BaseException:
        path.unlink(missing_ok=True)
        raise

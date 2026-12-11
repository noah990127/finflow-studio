"""Durable files from browser download events. Browser filenames are display metadata only."""
import base64
import hashlib
import json
import os
import re
import uuid
from pathlib import Path
from urllib.parse import urlsplit, unquote, urldefrag

from .conditions import wait_until

MAX_BYTES = 50 * 1024 * 1024
MAX_COUNT = 20
IMAGE_TIMEOUT = 15


# A named image may have a new URL on every run. Prefer a unique semantic
# attribute; otherwise use the browser-selected resource. Persist only a digest.
IMAGE_KEY = """el => {
    for (const attr of ['data-testid','alt','aria-label','title','id']) {
        const v = el.getAttribute(attr)
        if (v && [...el.ownerDocument.images].filter(i => i.getAttribute(attr) === v).length === 1)
            return [attr,v]
    }
    return el.currentSrc ? ['src',el.currentSrc] : null
}"""


def image_fingerprint(key):
    if not isinstance(key, list) or len(key) != 2 or not all(isinstance(x, str) for x in key):
        return None
    return hashlib.sha256(json.dumps(key, ensure_ascii=False).encode()).hexdigest()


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


def set_project_state(batch, file_id, saved):
    path = batch / f"{file_id}.json"
    receipt = json.loads(path.read_text())
    state = "saved" if saved else "failed"
    if receipt.get("projectState") in ("saved", state):
        return
    receipt["projectState"] = state
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(receipt, ensure_ascii=False))
    temp.replace(path)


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


def cached_image_resource(tree, info):
    # CDP lists document and resource URLs separately from their fragments.
    # Preserve the query: different query strings may return different files.
    document = urldefrag(info["doc"]).url
    image = urldefrag(info["url"]).url
    nodes = [tree] if info["mainFrame"] else list(tree.get("childFrames", []))
    frames = []
    while nodes:
        node = nodes.pop()
        if not info["mainFrame"]:
            nodes.extend(node.get("childFrames", []))
        if urldefrag(node["frame"]["url"]).url == document:
            frames.append(node)
    if not frames:
        raise ValueError("浏览器中找不到目标图片所在的页面，页面可能已切换")
    if len(frames) != 1:
        raise ValueError("多个内嵌页面使用相同地址，无法确认图片属于哪个页面")
    frame = frames[0]
    resources = [r for r in frame.get("resources", []) if r["type"] == "Image"
                 and urldefrag(r["url"]).url == image]
    if not resources:
        raise ValueError("图片已加载，但浏览器未列出对应的原始图片资源")
    if any(r.get("contentSize", 0) > MAX_BYTES for r in resources):
        raise ValueError("图片超过 50 MB")
    # getResourceContent identifies a response by frame ID and request URL.
    return {"frameId": frame["frame"]["id"], "url": image}


async def save_image(batch, page, locator, fallback, *, image_key=None):
    reason = "图片仍在加载或解码"
    # Re-resolve the native locator while the page renders. Return the URL
    # only after the same connected element and source have finished decoding.
    async def read():
        nonlocal reason
        state = await locator.evaluate("""async el => {
            if (!(el instanceof HTMLImageElement)) return {state:'wrong'}
            el.scrollIntoView({block:'nearest', inline:'nearest',behavior:'instant'})
            const src=el.currentSrc, key=(""" + IMAGE_KEY + """)(el)
            if (!src || !el.complete) return {state:'loading',key}
            if (!el.naturalWidth) return {state:'broken',key}
            try { await el.decode() } catch { return {state:'broken',key} }
            if (!el.isConnected || src!==el.currentSrc) return {state:'loading'}
            return {state:'ready',key:(""" + IMAGE_KEY + """)(el),url:src,doc:el.ownerDocument.URL,
                    mainFrame:window === window.top}
        }""")
        if image_key and state.get("key") and image_fingerprint(state["key"]) != image_key:
            reason = "目标图片与示范不符，请核对网页中的图片"
        elif state["state"]=="ready":
            return state
        else:
            reason = {"wrong":"目标元素已变更，当前不是图片", "broken":"图片加载或解码失败",
                      "loading":"图片仍在加载或图片源尚未就绪"}[state["state"]]
        return None

    info = await wait_until(read, seconds=IMAGE_TIMEOUT,
                            message=lambda: f"等待图片 {IMAGE_TIMEOUT:g} 秒后，{reason}")
    url = info["url"]
    scheme = urlsplit(url).scheme
    if scheme in {"blob", "data"}:
        payload = await locator.evaluate("""async (el,[limit,url]) => {
            if (el.currentSrc !== url) return null;
            const blob = await (await fetch(url)).blob();
            if (!blob.type.startsWith('image/') || blob.size > limit) return null;
            return await new Promise((yes,no)=>{const r=new FileReader(); r.onload=()=>yes(r.result.split(',')[1]);r.onerror=no;r.readAsDataURL(blob)});
        }""", [MAX_BYTES,url])
    elif scheme in {"https", "http"}:
        session = await page.context.new_cdp_session(page)
        try:
            await session.send("Page.enable")
            tree = (await session.send("Page.getResourceTree"))["frameTree"]
            resource = cached_image_resource(tree, info)
            data = await session.send("Page.getResourceContent", resource)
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

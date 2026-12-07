"""Deterministic browser-side evidence for staged project attachments.

The browser's layout snapshot is independent of the LLM's abbreviated DOM.
Never capture screenshots or page text in the durable checkpoint. A successful
file picker is not proof of upload or final business submission.
"""
import asyncio
import re
import unicodedata
from dataclasses import dataclass, field
from urllib.parse import urlsplit

from .interaction import BrowserTaskFailure

STYLES = ["display", "visibility", "opacity"]
POLL_DELAYS = (0, .5, 1, 2, 3, 4, 5, 6, 8)
STATUS = re.compile(r"上传中|上传失败|正在上传|uploading|upload failed|upload error", re.I)


def _text(strings, index):
    return strings[index] if type(index) is int and 0 <= index < len(strings) else ""


def _norm(value):
    return unicodedata.normalize("NFC", value).strip()


def _has_name(text, name):
    # Disallow matching a prefix of another filename, e.g. report.md.bak.
    return bool(re.search(r"(?<![\w.])" + re.escape(_norm(name)) + r"(?![\w.])", _norm(text)))


def _ancestors(parents, node):
    seen = set()
    while type(node) is int and 0 <= node < len(parents) and node not in seen:
        seen.add(node)
        yield node
        node = parents[node]


@dataclass(frozen=True)
class Surface:
    frame: str
    url: str
    anchor: int | None
    counts: dict
    pending: bool


def inspect_snapshot(snapshot, names, *, backend_node=None, previous=None, hosts):
    """Match only painted, non-input text in the original document/form.

    Before upload, record the existing filename counts. Afterward, require new
    evidence for every selected file in the same document. Existing filenames
    elsewhere cannot count as a successful new upload.
    """
    strings = snapshot.get("strings") or []
    for doc in snapshot.get("documents") or []:
        url = _text(strings, doc.get("documentURL"))
        frame = _text(strings, doc.get("frameId"))
        if urlsplit(url).hostname not in hosts:
            continue
        nodes = doc.get("nodes") or {}
        ids = nodes.get("backendNodeId") or []
        parents = nodes.get("parentIndex") or []
        if previous:
            if frame != previous.frame or url != previous.url:
                continue
            anchor = ids.index(previous.anchor) if previous.anchor in ids else None
            if previous.anchor is not None and anchor is None:
                continue
            if backend_node is not None and (backend_node not in ids or anchor is not None and anchor not in _ancestors(parents, ids.index(backend_node))):
                continue
        else:
            if backend_node not in ids:
                continue
            anchor = None
            # Prefer a semantically identifiable compose form/dialog, otherwise
            # use the exact frame and require new rendered evidence.
            for idx in _ancestors(parents, ids.index(backend_node)):
                tag = _text(strings, nodes["nodeName"][idx]).lower()
                attrs = [_text(strings, i) for i in nodes["attributes"][idx]]
                attrs = dict(zip(attrs[::2], attrs[1::2]))
                if tag in {"form", "dialog"} or attrs.get("role") == "dialog":
                    anchor = idx
                    break
        layout = doc.get("layout") or {}
        indices = layout.get("nodeIndex") or []
        bounds = layout.get("bounds") or []
        texts = layout.get("text") or []
        styles = layout.get("styles") or []
        style_by_node = {node: [_text(strings, s) for s in styles[i]]
                         for i, node in enumerate(indices) if i < len(styles) and styles[i]}
        def visible_node(node, chain):
            return (anchor is None or anchor in chain) and not any(
                _text(strings, nodes["nodeName"][n]).lower() in {"input", "textarea", "select", "option", "script", "style"}
                for n in chain) and not any((st := style_by_node.get(n, [])) and
                (st[0] == "none" or len(st) > 1 and st[1] in {"hidden", "collapse"}
                 or len(st) > 2 and st[2] == "0") for n in chain)

        # DOMSnapshot layout sometimes exposes only a clipped filename.
        # A rendered attachment chip may supply the full filename in its
        # title/aria-label, even when its visible text is fragmented. Count
        # these only within the original rendered draft scope and require
        # new evidence relative to the pre-selection baseline.
        pieces = []
        visible = {}
        for i, node in enumerate(indices):
            if i >= len(bounds):
                continue
            box = bounds[i]
            if len(box) != 4 or box[2] <= 0 or box[3] <= 0:
                continue
            chain = list(_ancestors(parents, node))
            if not visible_node(node, chain):
                continue
            visible[node] = chain
            value = _text(strings, texts[i]) if i < len(texts) else ""
            if value.strip():
                pieces.append((node, value, chain))

        # A single attachment often has a text leaf as well as a full-name
        # tooltip on its parent. Deduplicate nested evidence by node ancestry.
        attrs_by_node = {}
        for node, chain in visible.items():
            raw = nodes.get("attributes", [])
            if node >= len(raw):
                continue
            attrs = [_text(strings, i) for i in raw[node]]
            attrs = dict(zip(attrs[::2], attrs[1::2]))
            labels = [attrs[k] for k in ("title", "aria-label") if attrs.get(k)]
            if labels:
                attrs_by_node[node] = labels
        counts = {}
        for alias, name in names.items():
            direct = {node for node, value, _ in pieces if _has_name(value, name)}
            direct.update(node for node, labels in attrs_by_node.items()
                          if any(_has_name(label, name) for label in labels))
            # Nested spans (including a separate extension span) may contain
            # the full filename only when their text is combined. Restrict
            # assembly to contiguous rendered descendants of the same node.
            grouped = {}
            for node, value, chain in pieces:
                if node in direct:
                    continue
                for parent in chain[1:5]:
                    if parent == anchor or _text(strings, nodes["nodeName"][parent]).lower() in {"html","body","form","dialog"}:
                        break
                    grouped.setdefault(parent, []).append(value)
            for node, parts in grouped.items():
                if len(parts)>1 and _has_name("".join(parts), name):
                    direct.add(node)
            # Count the innermost evidence only: parent labels and descendant
            # text cannot inflate the number of newly selected attachments.
            counts[alias] = sum(not any(node != other and node in _ancestors(parents, other)
                                        for other in direct) for node in direct)
        pending = any(STATUS.search(value) for _, value, _ in pieces) or any(
            STATUS.search(label) for labels in attrs_by_node.values() for label in labels)
        return Surface(frame, url, ids[anchor] if anchor is not None else None, counts, pending)
    raise ValueError("无法定位原附件草稿页面或表单")


async def capture(session, names, hosts, *, backend_node=None, previous=None):
    snapshot = await session.cdp_client.send.DOMSnapshot.captureSnapshot(
        params={"computedStyles": STYLES}, session_id=session.session_id)
    return inspect_snapshot(snapshot, names, backend_node=backend_node, previous=previous, hosts=hosts)


@dataclass
class AttachmentCheckpoint:
    names: dict
    hosts: set
    selected: set = field(default_factory=set)
    attempted: set = field(default_factory=set)
    verified: set = field(default_factory=set)
    baseline: Surface | None = None
    session: object = None
    blocked: bool = False
    reason: str = ""
    submission: str = "NOT_DISPATCHED"
    rejected_submissions: int = 0
    last_rejection: str = ""
    target_id: str | None = None

    async def prepare(self, node, session, browser):
        if self.blocked:
            raise ValueError(self.reason)
        if self.baseline is None:
            self.baseline = await asyncio.wait_for(capture(session, self.names, self.hosts, backend_node=node.backend_node_id), 5)
            self.session = session
            self.target_id = getattr(browser, "agent_focus_target_id", None)
        else:
            if session.session_id != self.session.session_id:
                raise ValueError("附件控件已切换页面，不能混用不同草稿")
            if self.target_id != getattr(browser, "agent_focus_target_id", None):
                raise ValueError("活动标签页已变化")
            await asyncio.wait_for(capture(session, self.names, self.hosts, previous=self.baseline, backend_node=node.backend_node_id), 5)

    async def verify(self, browser):
        self.verified.clear()
        if self.selected != set(self.names) or not self.baseline:
            raise ValueError("还有附件未完成文件选择")
        if self.blocked:
            raise ValueError(self.reason)
        if self.target_id != getattr(browser, "agent_focus_target_id", None):
            self.blocked = True
            self.reason = "活动草稿标签页已变化；未派发最终提交"
            raise ValueError(self.reason)
        stable = False
        last = "原草稿附件控件尚未确认"
        for delay in POLL_DELAYS:
            if delay:
                await asyncio.sleep(delay)
            try:
                surface = await asyncio.wait_for(capture(self.session, self.names, self.hosts, previous=self.baseline), 5)
                good = {alias for alias, count in surface.counts.items() if count > self.baseline.counts[alias]}
                complete = good == set(self.names) and not surface.pending
                if complete and stable:
                    self.verified = good
                    return
                stable = complete
                if surface.pending:
                    last = "页面仍显示附件上传中或上传失败"
                elif good != set(self.names):
                    last = "未得到本轮附件的新可见凭据：" + "、".join(self.names[a] for a in self.names if a not in good)
                else:
                    last = "等待第二次稳定核验"
            except Exception:
                stable = False
                last = "原草稿页面的完整布局证据暂不可用"
        self.blocked = True
        self.reason = last + "；已停止自动试错，未派发最终提交，请保留草稿"
        raise ValueError(self.reason)

    def record_rejection(self, evidence):
        self.rejected_submissions += 1
        self.last_rejection = evidence
        self.submission = 'REJECTED'

    def mark_outcome_uncertain(self, reason):
        """The actual human-altered page is not the original verified draft."""
        self.verified.clear()
        self.submission = 'UNCERTAIN'
        self.blocked = True
        self.reason = reason

    async def recheck_after_handoff(self, browser):
        """One read-only recheck; never select files again or reset a dispatch."""
        if self.submission != 'NOT_DISPATCHED' or self.selected != set(self.names) or not self.baseline:
            return False
        self.blocked = False
        try:
            await self.verify(browser)
        except ValueError:
            self.blocked = True
            return False
        self.reason = ''
        return True

    def status(self):
        return {"revision":"attachment-checkpoint-v2",
                "phase":"BLOCKED" if self.blocked else "VERIFIED" if self.verified == set(self.names) else "SELECTING",
                "files":[{"alias":alias,"state":"DRAFT_VERIFIED" if alias in self.verified else
                          "SELECTED" if alias in self.selected else "SELECTION_UNCERTAIN" if alias in self.attempted else "PENDING"}
                         for alias in self.names],
                "submissionState":self.submission,"reason":self.reason,
                "rejectionCount":self.rejected_submissions,"lastRejection":self.last_rejection}

    def failure(self):
        if self.blocked:
            return BrowserTaskFailure("ATTACHMENT_VERIFICATION_BLOCKED", self.reason)
        return None


async def recover_draft_evidence(checkpoint, browser, human, progress):
    """Recheck the exact draft without granting input control or touching files.

    A missing rendering receipt is not an uncertain submission. Do not turn
    it into one by initiating a manual edit session. Wait only for explicit
    read-only rechecks while the original browser remains alive.
    """
    if (checkpoint.submission != 'NOT_DISPATCHED' or
            checkpoint.selected != set(checkpoint.names) or not checkpoint.baseline):
        return False
    await progress("附件已选择，正在自动复核原草稿页面")
    if await checkpoint.recheck_after_handoff(browser):
        return True
    for _ in range(3):
        receipt = await human("附件已经选入原草稿，但暂时没有完整可见凭据。原页面保持只读；可重新核验，不会重新选择附件或提交。", "CHECKPOINT")
        if not isinstance(receipt, dict) or receipt.get("kind") != "CHECKPOINT" or receipt.get("decision") != "completed":
            return False
        if await checkpoint.recheck_after_handoff(browser):
            return True
    return False

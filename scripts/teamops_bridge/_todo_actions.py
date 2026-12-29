"""Scoped employee writes, distinct from shared project and assignment queues."""
from base64 import b64decode
from hashlib import sha256
import re

from . import _TODO_ACTIONS, _check, _positive, _todo_id, _todo_text, _todo_version


_ROOT = "todos/actions/"
_CHUNK_BYTES = 384 * 1024
_PUBLIC = ("idempotencyKey", "employeeId", "projectKey", "externalId", "expectedVersion", "action")
_ALLOWED = frozenset((*_PUBLIC, "leaseId", "verifyOnly", "progress", "note", "attachment"))
_BUNDLE = frozenset((*_PUBLIC, "leaseId", "verifyOnly", "note", "attachments", "attachmentSha256"))
_MEDIA = {
    "text/csv": ".csv",
    "text/csv;charset=utf-8": ".csv",
    "text/csv; charset=utf-8": ".csv",
    "application/pdf": ".pdf",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": ".xlsx",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document": ".docx",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation": ".pptx",
}


def _metadata(meta):
    # No URLs, credentials, user paths or alternate data sources in this protocol.
    _check(isinstance(meta, dict) and meta.keys() == {"name", "mediaType", "size", "sha256"})
    name = _todo_text(meta["name"], 240)
    mime = _todo_text(meta["mediaType"], 160).lower()
    _check(mime in _MEDIA and name.lower().endswith(_MEDIA[mime])
           and not any(c in name for c in "/\\:"))
    size, digest = meta["size"], meta["sha256"]
    _check(_positive(size) and size <= 20 * 1024 * 1024)
    _check(isinstance(digest, str) and re.fullmatch("[a-f0-9]{64}", digest))
    return _MEDIA[mime]


def _attachment(http, lease, meta, index=None, root=_ROOT):
    _metadata(meta)
    size, digest = meta["size"], meta["sha256"]
    data = bytearray()
    while len(data) < size:
        params = {"leaseId": lease, "offset": len(data)}
        fields = {"offset", "content"}
        if index is None:
            page = http.request(_ROOT + "file", params)
        else:
            fields.add("fileIndex")
            page = http.request(root + "files-read", dict(params, fileIndex=index))
            _check(type(page.get("fileIndex")) is int and page["fileIndex"] == index)
        _check(page.keys() == fields and type(page["offset"]) is int
               and page["offset"] == len(data) and isinstance(page["content"], str))
        chunk = b64decode(page["content"], validate=True)
        expected = min(_CHUNK_BYTES, size - len(data))
        _check(0 < len(chunk) <= expected and (index is None or len(chunk) == expected))
        data.extend(chunk)
    _check(sha256(data).hexdigest() == digest)
    return dict(meta, data=bytes(data))


def _command(http, job, hashes=None, *, team=False):
    cmd = {key: job[key] for key in _PUBLIC}
    action = cmd["action"]
    if action == "PROGRESS":
        progress = job["progress"]
        _check(type(progress) is int and 0 <= progress <= 100)
        cmd["progress"] = progress
    else:
        _check(job.get("progress") is None)
    if job.get("note") is not None:
        cmd["note"] = _todo_text(job["note"], 4000, multiline=True)
    if hashes is not None:
        files = job["attachments"]
        _check(type(files) is list and len(files) == len(hashes))
        formats = {_metadata(meta) for meta in files}
        if team:
            _check(all(meta["size"] <= 10 * 1024 * 1024 for meta in files))
        else:
            _check(".csv" not in formats and len(formats) == len(files))
        _check(sum(meta["size"] for meta in files) <= 40 * 1024 * 1024
               and [meta["sha256"] for meta in files] == hashes)
        # No provider callback until every file has been reassembled and verified.
        cmd["attachments"] = [_attachment(http, job["leaseId"], meta, i, "workspace/" if team else _ROOT) for i, meta in enumerate(files)]
    elif job.get("attachment") is not None:
        _check(action == "SUBMIT")
        cmd["attachment"] = _attachment(http, job["leaseId"], job["attachment"])
    _check(action != "BLOCK" or "note" in cmd)
    _check(action != "SUBMIT" or "note" in cmd or "attachment" in cmd or "attachments" in cmd)
    return cmd


def process_one(http, execute, lookup, *, multiple=False, team=False):
    _check(not team or multiple)
    endpoint = ("workspace/" if team else _ROOT) + ("files-" if multiple else "")
    job = http.request(endpoint + "claim", {})
    if not job:
        return False
    lease = _todo_text(job.get("leaseId"), 256, identifier=True)
    body = {"leaseId": lease, "outcome": "UNCERTAIN"}
    try:
        if multiple and job.get("verifyOnly") is False:
            # A rejected manifest or chunk before dispatch is a known non-write.
            body["outcome"] = "FAILED"
        _check(job.keys() <= (_BUNDLE if multiple else _ALLOWED) and type(job["verifyOnly"]) is bool)
        key = _todo_text(job["idempotencyKey"], 256, identifier=True)
        actor = _todo_text(job["employeeId"], 256, identifier=True)
        project = _todo_text(job["projectKey"], 256, identifier=True)
        external = _todo_id(job["externalId"])
        version = _todo_version(job["expectedVersion"])
        _check(job["action"] in _TODO_ACTIONS)
        # No attachment access, replay or ability to change the target during reconciliation.
        hashes = None
        if multiple:
            hashes = job["attachmentSha256"]
            _check(job["action"] == "SUBMIT" and type(hashes) is list and (1 if team else 2) <= len(hashes) <= 4
                   and len(set(hashes)) == len(hashes)
                   and all(type(h) is str and re.fullmatch("[a-f0-9]{64}", h) for h in hashes))
        if job["verifyOnly"]:
            _check(not multiple or ("attachments" not in job and "note" not in job))
            result = lookup(key)
        else:
            cmd = _command(http, job, hashes, team=team)
            body["outcome"] = "UNCERTAIN"
            result = execute(cmd)
        _check(isinstance(result, dict) and type(result["outcome"]) is str)
        outcome = result["outcome"]
        if outcome == "SENT":
            rev = _todo_version(result["remoteVersion"])
            _check(rev > version and result["verifiedEmployeeId"] == actor
                   and result["projectKey"] == project and result["externalId"] == external)
            if multiple:
                actual = result.get("attachmentSha256")
                _check(type(actual) is list and all(type(h) is str for h in actual) and actual == hashes)
                body["attachmentSha256"] = hashes
            body.update(outcome=outcome, verifiedEmployeeId=actor, projectKey=project,
                        externalId=external, remoteVersion=rev)
        elif outcome in ("FAILED", "CONFLICT", "REVOKED"):
            body["outcome"] = outcome
    except Exception:
        # No guessed failure or provider error text. An ambiguous write needs independent lookup.
        pass
    # A lost acknowledgement must never cause a second execution here.
    ack = http.request(endpoint + "receipt", body)
    _check(ack.get("state") == body["outcome"])
    return True

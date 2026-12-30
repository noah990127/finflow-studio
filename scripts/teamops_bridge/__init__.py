"""TeamOps handoff for a trusted intranet adapter. No vendor SDKs or startup actions."""
from collections.abc import Callable, Iterable, Mapping
from dataclasses import dataclass
from datetime import UTC, datetime
from hashlib import sha256
from inspect import iscoroutinefunction
import json
import re
from typing import Literal, Self
import unicodedata
from urllib.parse import urlencode

from ._transport import BridgeError, Transport
from .events import CalendarEvent, Meeting, Progress

__version__ = "1.10.0"
_PUBLIC_JOB = ("id", "leaseUntil", "idempotencyKey", "objectId", "version", "payload")
_PAYLOAD_FIELDS = {
    "outlook": frozenset(("sender", "subject", "body", "recipients")),
    "wetask": frozenset(("title", "description", "criteria", "ownerEmployeeId", "projectKey", "dueAt", "priority")),
}

__all__ = ["Bridge", "BridgeError", "Receipt", "CalendarEvent", "Meeting", "Progress", "transcript_fields",
           "accept_minutes_attachment"]

# Match Java Pattern's \R. Python splitlines() recognizes extra separators.
_LINE_BREAK = re.compile(r"\r\n|[\n\v\f\r\x85\u2028\u2029]")
_TODO_DUE_AT = re.compile(
    r"(\d{4}-\d{2}-\d{2}T\d{2}:\d{2})(:\d{2}(?:\.\d{1,9})?)?"
    r"(Z|[+-](?:(?:0\d|1[0-7]):[0-5]\d|18:00))", re.ASCII)
_TODO_ACTIONS = frozenset(("CLAIM", "PROGRESS", "BLOCK", "RESUME", "SUBMIT"))


def _check(condition, message="TeamOps 响应字段无效。"):
    if not condition:
        raise BridgeError(message)


def _text(value):
    return isinstance(value, str) and bool(value.strip())


def _positive(value):
    return type(value) is int and value > 0


def _fields(event, schema):
    _check(isinstance(event, dict) and schema.__required_keys__ <= event.keys() <= schema.__annotations__.keys(),
           "事件字段不匹配，请仅提交标准化后的字段。")


def _check_speakers(groups, project, host, participants, host_lines, raw):
    _check(_text(project) and len(project) <= 64 and project == project.strip()
           and isinstance(groups, dict) and 1 <= len(groups) <= 1000 and isinstance(participants, list)
           and isinstance(host_lines, list), "请提供准确的项目、参会人和主持人行号。")
    occupied = set(host_lines)
    for person, indexes in groups.items():
        _check(_text(person) and person != host and person in participants and type(indexes) is list
               and 0 < len(indexes) <= 5000 - len(occupied), "请核对指令人身份和在场记录。")
        for i in indexes:
            _check(_positive(i) and i <= len(raw) and raw[i - 1].strip() and i not in occupied,
                   "指令人行号无效或与其他发言重叠。")
            occupied.add(i)


def transcript_fields(host_employee_id: str, segments: Iterable[tuple[str | None, str]], *,
                      speaker_employee_ids: Iterable[str] = ()) -> dict:
    """Build transcript and one-based host lines together, from verified speaker IDs only.

    Pass None for a segment without a trustworthy, single speaker. No speaker names
    or commands in the text are consulted. Keep the returned fields together.
    Opt in to additional verified speakers with their authoritative employee IDs.
    """
    _check(_text(host_employee_id), "请提供已核实的主持人工号。")
    _check(not isinstance(speaker_employee_ids, str), "请提供指令人工号列表。")
    approved = list(speaker_employee_ids)
    _check(len(approved) <= 1000 and all(_text(x) and x != host_employee_id for x in approved)
           and len(set(approved)) == len(approved), "指令人工号无效或重复。")
    lines, verified, speakers = [], [], {}
    for segment in segments:
        _check(isinstance(segment, (tuple, list)) and len(segment) == 2, "请提供逐段发言人工号和原文。")
        employee_id, text = segment
        _check(isinstance(text, str) and (employee_id is None or _text(employee_id)), "转写分段格式错误。")
        for line in _LINE_BREAK.split(text):
            lines.append(line)
            if employee_id == host_employee_id and line.removeprefix("\ufeff").strip():
                verified.append(len(lines))
            elif employee_id in approved and line.removeprefix("\ufeff").strip():
                speakers.setdefault(employee_id, []).append(len(lines))
    result = {"hostEmployeeId": host_employee_id, "transcript": "\n".join(lines), "verifiedHostLines": verified}
    if speakers:
        result["verifiedSpeakerLines"] = speakers
    return result


@dataclass(frozen=True, slots=True, repr=False)
class Receipt:
    """FAILED requires positive evidence that the downstream operation did not occur."""
    outcome: Literal["SENT", "FAILED", "UNCERTAIN"]
    external_id: str | None = None
    attachment_sha256: str | None = None

    def __post_init__(self):
        _check(self.attachment_sha256 is None or self.outcome == "SENT" and isinstance(self.attachment_sha256, str)
               and re.fullmatch("[a-f0-9]{64}", self.attachment_sha256), "附件回执无效。")
        if self.outcome == "SENT":
            _check(_text(self.external_id) and re.fullmatch(r"[A-Za-z0-9_:.@/-]{1,160}", self.external_id),
                   "外部回执编号无效。")
        else:
            _check(self.outcome in ("FAILED", "UNCERTAIN") and self.external_id is None, "回执状态无效。")

    @classmethod
    def sent(cls, external_id: str, *, attachment_sha256: str | None = None) -> Self:
        return cls("SENT", external_id, attachment_sha256)

    @classmethod
    def failed(cls) -> Self:
        return cls("FAILED")

    @classmethod
    def uncertain(cls) -> Self:
        return cls("UNCERTAIN")


def accept_minutes_attachment(handler):
    """Opt in only on adapters which deliver the reviewed TXT bytes and verify delivery."""
    handler.__teamops_minutes_attachment__ = True
    return handler


def _validate_job(job: dict, provider: str):
    _check(isinstance(job, dict) and _positive(job.get("version")))
    _check(all(_text(job.get(key)) for key in ("id", "lease", "leaseUntil", "idempotencyKey", "objectId")))
    try:
        expiry = datetime.fromisoformat(job["leaseUntil"])
        _check(expiry.tzinfo is not None and expiry > datetime.now(UTC), "租约已过期，请核对服务器时钟。")
    except ValueError:
        raise BridgeError("租约时间无效。") from None
    if "actorEmployeeId" in job:
        _check(provider == "wetask" and _text(job["actorEmployeeId"]) and len(job["actorEmployeeId"]) <= 256)
    payload = job.get("payload")
    _check(isinstance(payload, dict))
    attach = provider == "outlook" and "attachment" in payload
    _check(payload.keys() == _PAYLOAD_FIELDS[provider] | ({"attachment"} if attach else set()))
    if provider == "outlook":
        recipients = payload.get("recipients")
        _check(all(_text(payload.get(key)) for key in ("sender", "subject", "body")))
        _check(isinstance(recipients, list) and recipients and all(_text(r) for r in recipients))
        if attach:
            file = payload["attachment"]
            content = payload["body"].encode("utf-8")
            _check(isinstance(file, dict) and file.keys() == {"name", "size", "sha256"}
                   and file["name"] == f"minutes-v{job['version']}.txt"
                   and _positive(file["size"]) and file["size"] == len(content)
                   and file["sha256"] == sha256(content).hexdigest(), "附件与确认内容不一致。")
        _check(all("\r" not in s and "\n" not in s for s in [payload["sender"], payload["subject"], *recipients]))
    else:
        _check(all(_text(payload.get(key)) for key in
                   ("title", "criteria", "ownerEmployeeId", "projectKey", "dueAt", "priority")))
        _check(isinstance(payload.get("description"), str))


def _todo_text(value, limit, *, identifier=False, optional=False, multiline=False):
    _check(isinstance(value, str) and len(value) <= limit and (optional or value.strip())
           and all((multiline and c in "\r\n\t") or unicodedata.category(c) not in ("Cc", "Cf", "Cs") for c in value)
           and len(value.encode("utf-16-le")) <= 2 * limit)
    if identifier:
        _check(not any(c.isspace() for c in value))
    return value


def _todo_version(value):
    _check(_positive(value) and value < 2**53)
    return value


def _todo_id(external):
    _check(_text(external) and re.fullmatch(r"[A-Za-z0-9_:.@/-]{1,160}", external))
    return external


def _todo_item(row, employee):
    item = dict(employeeId=employee, externalId=_todo_id(row["externalId"]),
                projectKey=_todo_text(row["projectKey"], 256, identifier=True),
                title=_todo_text(row["title"], 240), status=_todo_text(row["status"], 64))
    for key, limit in (("projectName", 160), ("priority", 32)):
        if row.get(key) is not None:
            item[key] = _todo_text(row[key], limit, optional=True)
    if (progress := row.get("progress")) is not None:
        _check(type(progress) is int and 0 <= progress <= 100)
        item["progress"] = progress
    if (version := row.get("version")) is not None:
        item["version"] = _todo_version(version)
    if (description := row.get("description")) is not None:
        item["description"] = _todo_text(description, 4000, optional=True, multiline=True)
    if (actions := row.get("actions")) is not None:
        _check(isinstance(actions, list) and len(actions) <= len(_TODO_ACTIONS)
               and all(isinstance(a, str) and a in _TODO_ACTIONS for a in actions)
               and len(set(actions)) == len(actions) and (not actions or "version" in item))
        item["actions"] = list(actions)
    if (due := row.get("dueAt")) is not None:
        match = _TODO_DUE_AT.fullmatch(due)
        _check(match)
        datetime.fromisoformat(due)  # Also check the calendar date and time.
        # Java Instant requires seconds. Preserve any supplied nanoseconds.
        minute, seconds, zone = match.groups()
        item["dueAt"] = minute + (seconds or ":00") + zone
    return item


def _todo_pages(lookup, employee):
    # Only PAGE receipts are staged. READY commits the entire read after upstream exhaustion.
    try:
        answer = lookup(employee)
        if answer is None:
            yield "LOGIN_REQUIRED", []
            return
        _check(isinstance(answer, tuple) and len(answer) == 2)
        actual, rows = answer
        _check(_text(actual))
        if actual != employee:
            yield "MISMATCH", []
            return
        _check(not isinstance(rows, (str, bytes, bytearray, Mapping)))
        seen, items, page_bytes = {}, [], 0
        for row in rows:
            _check(isinstance(row, dict) and _text(row.get("employeeId")))
            if row["employeeId"] != employee:  # Check even duplicates across page boundaries.
                yield "MISMATCH", []
                return
            item = _todo_item(row, employee)
            key = (item["projectKey"], item["externalId"])
            grant = (item.get("version"), frozenset(item.get("actions", ())))
            if key in seen:
                # Never merge different revisions or grants across a moving source cursor.
                _check(seen[key] == grant)
                continue
            seen[key] = grant
            # A page of 100 long descriptions can exceed the 1 MiB TLS gateway limit.
            encoded = len(json.dumps(item, ensure_ascii=False, separators=(",", ":")).encode()) + 1
            if items and page_bytes + encoded > 900 * 1024:
                yield "PAGE", items
                items, page_bytes = [], 0
            items.append(item)
            page_bytes += encoded
            if len(items) == 100:
                yield "PAGE", items
                items, page_bytes = [], 0
        yield "READY", items
    except Exception:
        # No exception text, credentials, or incomplete items in a failure receipt.
        yield "UNAVAILABLE", []


class Bridge:
    """One environment-configured TeamOps tenant and provider for this client's lifetime."""

    def __init__(self):
        self._http = Transport()

    @classmethod
    def from_env(cls) -> Self:
        return cls()

    @property
    def provider(self) -> str:
        return self._http.provider

    @property
    def tenant(self) -> str:
        return self._http.tenant

    def _allow(self, *providers):
        _check(self.provider in providers, "当前连接不支持该操作。")

    def ready(self) -> dict:
        result = self._http.request("ready")
        _check(result.get("provider") == self.provider and result.get("ready") is True)
        return result

    def evidence_once(self, read: Callable[[dict], dict]) -> bool:
        """Collect one private, read-only excerpt with the employee's current delegation.

        Verify the principal and the exact project independently. Return only a short excerpt,
        never the raw response, a credential, a mail attachment, or provider metadata.
        """
        self._allow("wetask", "outlook")
        from .v1 import _check_handler
        _check_handler(read)
        job = self._http.request("evidence/claim", {})
        if not job:
            return False
        lease = _todo_text(job.get("leaseId"), 256, identifier=True)
        body = {"leaseId": lease, "state": "FAILED"}
        try:
            scoped = self.provider == "wetask"
            extra = {"projectKey"} if scoped else set()
            _check(job.keys() == {"leaseId", "employeeId", "keyword"} | extra)
            employee = _todo_text(job["employeeId"], 256, identifier=True)
            keyword = _todo_text(job["keyword"], 64)
            _check(len(keyword) >= 2 and keyword == keyword.strip() and keyword[0].isalnum()
                   and all(c.isalnum() or c in " _.-" for c in keyword))
            _check("://" not in employee)
            fields = dict(employeeId=employee, keyword=keyword)
            if scoped:
                project = _todo_text(job["projectKey"], 256, identifier=True)
                _check("://" not in project)
                fields["projectKey"] = project
            result = read(fields)
            _check(type(result) is dict)
            state = result["state"]
            _check(type(state) is str and state in ("READY", "EMPTY", "DENIED"))
            allowed = {"state", "verifiedEmployeeId"} | extra
            if state == "READY":
                allowed.add("excerpt")
                _check(type(result["excerpt"]) is str)
                _todo_text(result["excerpt"], 3000, multiline=True)
            _check(result.keys() == allowed and type(result["verifiedEmployeeId"]) is str
                   and result["verifiedEmployeeId"] == employee)
            if scoped:
                _check(type(result["projectKey"]) is str and result["projectKey"] == project)
            body.update(result)
        except Exception:
            # Failed reads never relay vendor errors, partial text or unverified user identifiers.
            body = {"leaseId": lease, "state": "FAILED"}
        ack = self._http.request("evidence/receipt", body)
        _check(ack.get("accepted") is True)
        return True

    def list_todos_once(self, lookup: Callable[[str], tuple[str, Iterable[dict]] | None]) -> bool:
        """Read all pages through one verified personal WeTask session, never a service account.
        Return None from lookup only for missing authorization. Raise on any incomplete read.
        """
        self._allow("wetask")
        from .v1 import _check_handler
        _check_handler(lookup)
        job = self._http.request("todos/claim", {})
        if not job:
            return False
        lease = _todo_text(job.get("leaseId"), 256, identifier=True)
        employee = _todo_text(job.get("employeeId"), 256, identifier=True)
        for page, (state, items) in enumerate(_todo_pages(lookup, employee), start=1):
            body = dict(leaseId=lease, state=state, page=page, items=items)
            if state in ("PAGE", "READY"):
                body["verifiedEmployeeId"] = employee
            # Never retry or continue reading after a missing or rejected acknowledgement.
            ack = self._http.request("todos/receipt", body)
            _check(ack.get("accepted") is True)
        return True

    def list_projects_once(self, lookup: Callable[[str], tuple[str, list[dict]] | None]) -> bool:
        """One WeTask personal read. Require upstream identity, never a catalog/service account.
        Only key and name cross the bridge. None means authorization is required.
        """
        self._allow("wetask")
        from .v1 import _check_handler
        _check_handler(lookup)
        job = self._http.request("projects/claim", {})
        lease, employee = job.get("leaseId"), job.get("employeeId")
        if lease is None and employee is None:
            return False
        _check(_text(lease) and _text(employee) and len(employee) <= 256)
        body = {"leaseId": lease, "state": "UNAVAILABLE", "items": []}
        try:
            answer = lookup(employee)
            if answer is None:
                body["state"] = "LOGIN_REQUIRED"
            else:
                actual, rows = answer
                _check(_text(actual))
                if actual != employee:
                    body["state"] = "MISMATCH"
                else:
                    _check(isinstance(rows, list))
                    seen, items = set(), []
                    for row in rows[:500]:
                        key, name = row["key"], row["name"]
                        _check(_text(key) and _text(name) and key not in seen)
                        _check(len(key.encode("utf-16-le")) <= 512 and len(name.encode("utf-16-le")) <= 320)
                        _check(all(char.isprintable() for char in key + name))
                        seen.add(key)
                        items.append({"key": key, "name": name})
                    body.update(state="PARTIAL" if len(rows) > 500 else "READY",
                                verifiedEmployeeId=actual, items=items)
        except Exception:
            # No upstream exceptions, authorization URLs or partial records in errors.
            pass
        result = self._http.request("projects/receipt", body)
        _check(result.get("accepted") is True)
        return True

    def check_account_once(self, verify: Callable[[str], str | None]) -> bool:
        """Verify an existing personal delegation. None means login is required.
        Never forward exceptions, credentials, or another employee's identity.
        """
        self._allow("wetask")
        from .v1 import _check_handler
        _check_handler(verify)
        job = self._http.request("account/claim", {})
        lease, employee = job.get("leaseId"), job.get("employeeId")
        if lease is None and employee is None:
            return False
        _check(_text(lease) and _text(employee) and len(employee) <= 256)
        body = {"leaseId": lease, "state": "UNAVAILABLE"}
        try:
            actual = verify(employee)
            if actual is None:
                body["state"] = "LOGIN_REQUIRED"
            elif _text(actual):
                if actual == employee:
                    body.update(state="CONNECTED", verifiedEmployeeId=actual)
                else:
                    body["state"] = "MISMATCH"
        except Exception:
            # The upstream response may contain confidential authentication data.
            pass
        result = self._http.request("account/receipt", body)
        _check(result.get("accepted") is True)
        return True

    def pair_group(self, code: str, verified_employee_id: str, group_id: str, *, verified_admin: bool) -> dict:
        """Bind a group only after WeLink verified the applicant's current admin role."""
        self._allow("welink")
        _check(verified_admin is True, "请先核实申请人是当前群管理员。")
        from ._chat import pair
        return pair(self._http, code, verified_employee_id, group_id)

    def share_chat(self, verified_employee_id: str, selected_text: str, *, explicit_share: bool,
                   group_id: str | None = None) -> dict:
        """Relay one user-selected excerpt to the verified sender's open browser slot.

        Only a verified, explicit share to an approved WeLink bot may trigger this call.
        Supply a verified group ID for group excerpts. Never fall back to private
        sharing on failure or derive identity, group or permission from text.
        """
        self._allow("welink")
        _check(explicit_share is True, "请先确认用户明确选择并分享了这段文字。")
        from ._chat import relay
        return relay(self._http, verified_employee_id, selected_text, group_id)

    def import_meeting(self, event: Meeting) -> dict:
        self._allow("welink")
        _fields(event, Meeting)
        _check(event["consent"] is True, "请先确认已获转写处理授权。")
        _check(_text(event["transcript"]) and len(event["transcript"]) <= 100_000, "请检查转写内容和长度。")
        if "verifiedHostLines" in event:
            indexes = event["verifiedHostLines"]
            lines = _LINE_BREAK.split(event["transcript"].removeprefix("\ufeff"))
            _check(isinstance(indexes, list) and len(indexes) <= 5000
                   and all(_positive(i) and i <= len(lines) and lines[i - 1].strip() for i in indexes)
                   and len(set(indexes)) == len(indexes), "已核验的主持人发言行号无效。")
        if "verifiedSpeakerLines" in event:
            _check("verifiedHostLines" in event, "请提供主持人行号，没有时使用空列表。")
            _check_speakers(event["verifiedSpeakerLines"], event.get("projectId"), event["hostEmployeeId"],
                            event["participantEmployeeIds"], event["verifiedHostLines"], lines)
        result = self._http.request("meetings", event)
        _check(_text(result.get("meetingId")) and type(result.get("replayed")) is bool
               and type(result.get("assignedCount")) is int and result["assignedCount"] >= 0)
        return result

    def sync_calendar(self, event: CalendarEvent) -> dict:
        self._allow("outlook")
        _fields(event, CalendarEvent)
        _check(_positive(event["version"]) and type(event["cancelled"]) is bool, "日程版本或取消标记无效。")
        if "seriesId" in event:
            series = event["seriesId"]
            _check(type(series) is str and series == series.strip()
                   and re.fullmatch(r"[^\x00-\x1f\x7f-\x9f\ud800-\udfff]{1,512}", series)
                   and len(series.encode("utf-16-le")) <= 1024, "请检查日程系列编号。")
        details = {"title", "startsAt", "endsAt", "timeZone"}
        if event["cancelled"]:
            _check(details.isdisjoint(event), "取消日程时请省略标题、起止时间和时区。")
        else:
            _check(details <= event.keys(), "请补齐日程标题、起止时间及所在时区。")
        result = self._http.request("calendar", event)
        _check(_positive(result.get("version")) and result["version"] == event["version"]
               and type(result.get("replayed")) is bool and result.get("cancelled") is event["cancelled"])
        return result

    def progress(self, event: Progress) -> dict:
        self._allow("wetask")
        _fields(event, Progress)
        _check(_positive(event["version"]) and _positive(event["sourceVersion"])
               and event["action"] in ("CLAIM", "PROGRESS", "BLOCK", "RESUME", "SUBMIT"),
               "请检查 WeTask 动作和版本。")
        result = self._http.request("progress", event)
        _check(result.get("outcome") in ("APPLIED", "DUPLICATE", "STALE") and _positive(result.get("version")))
        return result

    def _page(self, route, after, size):
        _check(isinstance(after, str) and len(after) <= 64 and _positive(size) and size <= 200, "分页参数无效。")
        result = self._http.request(route + "?" + urlencode({"after": after, "size": size}))
        _check(isinstance(result.get("items"), list) and isinstance(result.get("nextAfter"), str))
        _check(not result["nextAfter"] or result["nextAfter"] != after)
        return result

    def links(self, after: str = "", size: int = 100) -> dict:
        self._allow("wetask")
        return self._page("links", after, size)

    def uncertain(self, after: str = "", size: int = 100) -> dict:
        self._allow("wetask", "outlook")
        return self._page("uncertain", after, size)

    def claim(self) -> dict | None:
        self._allow("wetask", "outlook")
        response = self._http.request("claim", {})
        _check("job" in response)
        job = response["job"]
        if job is not None:
            _validate_job(job, self.provider)
        return job

    def _report(self, route, job_id, lease, receipt):
        self._allow("wetask", "outlook")
        _check(_text(job_id) and _text(lease) and isinstance(receipt, Receipt), "请检查任务编号、租约和回执。")
        data = {"id": job_id, "lease": lease, "outcome": receipt.outcome}
        if receipt.external_id is not None:
            data["externalId"] = receipt.external_id
        if receipt.attachment_sha256 is not None:
            self._allow("outlook")
            data["attachmentSha256"] = receipt.attachment_sha256
        result = self._http.request(route, data)
        _check(result.get("state") == receipt.outcome)
        return result

    def receipt(self, job_id: str, lease: str, receipt: Receipt) -> dict:
        return self._report("receipt", job_id, lease, receipt)

    def reconcile(self, job_id: str, lease: str, receipt: Receipt) -> dict:
        """Only after independent verification with the provider. Never re-executes the action."""
        _check(isinstance(receipt, Receipt) and receipt.outcome != "UNCERTAIN", "请先向外部系统核实结果。")
        return self._report("reconcile", job_id, lease, receipt)

    def dispatch_once(self, handler: Callable[[dict], Receipt]) -> str | None:
        """Claim at most one job. Bad returns and handler exceptions mean unknown delivery."""
        _check(callable(handler) and not iscoroutinefunction(handler)
               and not iscoroutinefunction(handler.__call__), "请提供同步发送处理函数。")
        job = self.claim()
        if job is None:
            return None
        # Preserve the server's id and lease separately from mutable adapter input.
        public = {key: job[key] for key in _PUBLIC_JOB}
        if "actorEmployeeId" in job:
            public["actorEmployeeId"] = job["actorEmployeeId"]
        file = job["payload"].get("attachment")
        expected = file["sha256"] if file else None
        if file:
            if getattr(handler, "__teamops_minutes_attachment__", False) is not True:
                return self.receipt(job["id"], job["lease"], Receipt.failed())["state"]
            public["payload"] = {**job["payload"], "attachment": {
                **file, "data": job["payload"]["body"].encode("utf-8")}}
        try:
            outcome = handler(public)
            if not isinstance(outcome, Receipt) or (
                    outcome.outcome == "SENT" and outcome.attachment_sha256 != expected):
                outcome = Receipt.uncertain()
        except Exception:
            outcome = Receipt.uncertain()
        # Never re-invoke the adapter on a transport error, including a lost acknowledgement.
        return self.receipt(job["id"], job["lease"], outcome)["state"]

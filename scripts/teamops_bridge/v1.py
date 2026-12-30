"""Stable, explicitly bound interface for an externally installed adapter.

The enterprise service owns authentication, scheduling and source checkpoints.
The SDK never discovers plugins or loads code from a path supplied in a request.
"""
from collections.abc import Callable, Iterable
from dataclasses import dataclass, field
import inspect
from typing import Literal

from . import (Bridge, BridgeError, CalendarEvent, Meeting, Progress, Receipt, accept_minutes_attachment,
               _PAYLOAD_FIELDS, _PUBLIC_JOB, __version__, _check, _positive, _text, transcript_fields)

__all__ = ["PROTOCOL", "Adapter", "BridgeError", "CalendarEvent", "Meeting",
           "Progress", "Receipt", "Reconciliation", "contract", "transcript_fields", "accept_minutes_attachment"]

PROTOCOL = "teamops-bridge/v1"
_EVENTS = {"welink": Meeting, "outlook": CalendarEvent, "wetask": Progress}


def contract() -> dict:
    """Describe this client offline. No environment inspection or network I/O."""
    providers = {}
    for provider, schema in _EVENTS.items():
        methods = ["ready", "ingest"]
        if provider == "welink":
            methods.extend(["pair_group", "share_chat"])
        else:
            methods.extend(["dispatch_once", "reconcile_page", "evidence_once", "agent_once", "agent_reconcile"])
            if provider == "wetask":
                methods.extend(["links", "check_account_once", "list_projects_once", "workspace_once",
                                "list_todos_once", "todo_action_once", "todo_files_once", "workspace_files_once"])
        providers[provider] = {
            "methods": methods,
            "event": schema.__name__,
            "payloadFields": sorted(_PAYLOAD_FIELDS.get(provider, ())),
            "required": sorted(schema.__required_keys__),
            "optional": sorted(schema.__optional_keys__),
        }
    providers["wetask"]["optionalJobFields"] = ["actorEmployeeId"]
    providers["outlook"]["optionalPayloadFields"] = ["attachment"]
    providers["outlook"]["minutesAttachment"] = {
        "optIn": "accept_minutes_attachment", "content": "utf8-body", "receiptField": "attachmentSha256"}
    return {"protocol": PROTOCOL, "version": __version__, "providers": providers,
            "jobFields": list(_PUBLIC_JOB), "outcomes": ["SENT", "FAILED", "UNCERTAIN"]}


@dataclass(frozen=True, slots=True)
class Reconciliation:
    sent: int
    failed: int
    unresolved: int
    next_after: str = field(repr=False)


def _check_handler(handler):
    # Fail before claiming a job, including for async/generator callable objects.
    error = "适配器需要能接收单个参数的同步回调。"
    _check(callable(handler), error)
    for check in (inspect.iscoroutinefunction, inspect.isasyncgenfunction, inspect.isgeneratorfunction):
        _check(not check(handler) and not check(handler.__call__), error)
    try:
        inspect.signature(handler).bind(object())
    except (TypeError, ValueError):
        raise BridgeError(error) from None


class Adapter:
    """Bind one verified intranet tenant mapping and provider to one TeamOps client."""

    def __init__(self, *, tenant: str, provider: Literal["wetask", "outlook", "welink"],
                 deliver: Callable[[dict], Receipt] | None = None,
                 lookup: Callable[[str], Receipt] | None = None):
        self._bridge = Bridge.from_env()
        _check(provider == self._bridge.provider and tenant == self._bridge.tenant,
               "企业适配器与工作台配置的租户或服务不一致。")
        if deliver is not None or lookup is not None:
            _check(provider in ("wetask", "outlook"), "当前服务不支持外发或核对。")
            _check_handler(lookup)
            if deliver is not None:
                _check_handler(deliver)
        self._deliver, self._lookup = deliver, lookup

    def agent_once(self, identify: Callable[[str], str], execute: Callable[[dict], dict],
                   *, remember: Callable[[dict], bool] | None = None) -> bool:
        """Run one delegated search or human-approved operation. Both handlers must bind the
        same employee, with native ACLs, provider-side idempotency and conditional version checks.
        A failed identity check never enters execute. Lost writes are not automatically repeated.
        """
        self._bridge._allow("outlook", "wetask")
        _check_handler(identify)
        _check_handler(execute)
        if remember is not None:
            _check_handler(remember)
        http = self._bridge._http
        job = http.request("agent/claim", {})
        if not job:
            return False
        lease = job.get("lease")
        _check(_text(lease))
        response = dict(lease=lease, state="REVOKED")
        try:
            employee, op, payload = job["employeeId"], job["operation"], job["payload"]
            _check(set(job) == {"lease", "requestId", "employeeId", "operation", "payload"})
            _check(_text(employee) and _text(job["requestId"]) and isinstance(payload, dict))
            _check(op in ({"SEARCH", "SEND_MAIL"} if self._bridge.provider == "outlook" else
                         {"SEARCH", "CREATE", "CLAIM", "PROGRESS", "BLOCK", "RESUME", "SUBMIT"}))
            _check(set(payload) <= {"keyword", "project", "key", "version", "recipient", "subject", "text", "progress"})
            if op == "SEARCH":
                _check(_text(payload.get("keyword")) and len(payload["keyword"]) <= 100)
            elif op == "SEND_MAIL":
                _check(all(_text(payload.get(k)) for k in ("recipient", "subject", "text")))
            elif op == "CREATE":
                _check(_text(payload.get("project")) and _text(payload.get("subject")))
            else:
                _check(all(_text(payload.get(k)) for k in ("project", "key")) and _positive(payload["version"]))
                if op == "PROGRESS":
                    _check(type(payload.get("progress")) is int and 0 <= payload["progress"] <= 100)
            _check(identify(employee) == employee)
            if op != "SEARCH" and remember is not None:
                # Keep the lease in the trusted bridge only. The executor never
                # receives it. No external write without a durable checkpoint.
                response["state"] = "FAILED"
                _check(remember(dict(tenant=self._bridge.tenant, provider=self._bridge.provider,
                                     requestId=job["requestId"], employeeId=employee, lease=lease)) is True)
            response["state"] = "FAILED" if op == "SEARCH" else "UNCERTAIN"
            result = execute({k: v for k, v in job.items() if k != "lease"})
            _check(result["verifiedEmployeeId"] == employee)
            state = result["state"]
            if op == "SEARCH":
                _check(state == "READY" and isinstance(result["items"], list) and len(result["items"]) <= 8)
                items = []
                for entry in result["items"]:
                    _check(_text(entry["title"]) and isinstance(entry["excerpt"], str))
                    item = dict(title=entry["title"], excerpt=entry["excerpt"], actions=[], version=0)
                    if self._bridge.provider == "wetask":
                        _check(_positive(entry["version"]) and _text(entry["project"]) and _text(entry["key"]))
                        _check(isinstance(entry["actions"], list) and set(entry["actions"]) <=
                               {"CLAIM", "PROGRESS", "BLOCK", "RESUME", "SUBMIT"})
                        item.update({k: entry[k] for k in ("project", "key", "version", "actions")})
                    items.append(item)
                response = dict(lease=lease, state="READY", verifiedEmployeeId=employee, items=items)
            else:
                _check(state in {"SENT", "CONFLICT", "REVOKED", "FAILED", "UNCERTAIN"})
                if state == "SENT":
                    _check(_text(result["externalId"]))
                    response["externalId"] = result["externalId"]
                response.update(state=state, verifiedEmployeeId=employee)
        except Exception:
            # Neither connector exceptions, unverified data nor raw provider responses leave the adapter.
            pass
        # An interrupted write acknowledgement is safe to repeat with the exact
        # same lease and body. Never replay claim, identify or execute.
        try:
            accepted = http.request("agent/receipt", response)
        except BridgeError as error:
            if job.get("operation") == "SEARCH" or error.status not in (None, 500, 502, 503, 504):
                raise
            accepted = http.request("agent/receipt", response)
        _check(accepted == {"accepted": True})
        return True

    def agent_reconcile(self, checkpoint: dict, identify: Callable[[str], str], lookup: Callable[[str], dict]) -> bool:
        """Resolve only a previously journalled operation, never dispatch it.
        lookup must independently verify the employee and the original request id.
        Missing or inconclusive results leave the original write protected.
        """
        self._bridge._allow("outlook", "wetask")
        _check_handler(identify)
        _check_handler(lookup)
        _check(isinstance(checkpoint, dict) and set(checkpoint) ==
               {"tenant", "provider", "requestId", "employeeId", "lease"})
        _check(checkpoint["tenant"] == self._bridge.tenant and checkpoint["provider"] == self._bridge.provider)
        employee, key, lease = (checkpoint[k] for k in ("employeeId", "requestId", "lease"))
        _check(all(_text(v) for v in (employee,key,lease)))
        try:
            if identify(employee) != employee:
                return False
            result = lookup(key)
        except Exception:
            return False
        if not isinstance(result, dict) or result.get("state") in (None, "UNCERTAIN"):
            return False
        _check(result.get("verifiedEmployeeId") == employee and result.get("requestId") == key)
        state = result["state"]
        _check(state in ("SENT", "FAILED", "CONFLICT", "REVOKED"))
        response = dict(lease=lease, verifiedEmployeeId=employee, state=state)
        if state == "SENT":
            _check(_text(result.get("externalId")))
            response["externalId"] = result["externalId"]
        _check(self._bridge._http.request("agent/receipt", response) == {"accepted": True})
        return True

    def workspace_once(self, execute: Callable[[dict], dict], lookup: Callable[[str], dict]) -> bool:
        """One scoped operation. A lost lease can only be reconciled by its idempotency key."""
        self._bridge._allow("wetask")
        _check_handler(execute)
        _check_handler(lookup)
        http = self._bridge._http
        job = http.request("workspace/claim", {})
        if not job:
            return False
        lease, key, actor = job.get("leaseId"), job.get("idempotencyKey"), job.get("employeeId")
        _check(_text(lease) and _text(key) and _text(actor))
        body = {"leaseId": lease, "outcome": "UNCERTAIN"}
        try:
            op, target, ver = job["operation"], job["projectKey"], job["expectedVersion"]
            _check(op in ("CONNECT", "REFRESH", "CREATE", "UPDATE", "DELETE", "PROGRESS"))
            _check(type(ver) is int and ver >= 0 and (ver or op not in ("UPDATE", "DELETE")))
            _check(target == "" if op == "CREATE" else _text(target))
            if job["verifyOnly"] is True:
                result = lookup(key)
            else:
                _check(job["verifyOnly"] is False)
                fields = job["fields"]
                allowed = {"CREATE": {"name", "goal", "status"}, "UPDATE": {"name", "goal", "status"},
                           "PROGRESS": {"externalId", "employeeId", "action", "status", "progress"}}
                _check(isinstance(fields, dict) and fields.keys() == allowed.get(op, set()))
                result = execute(dict(idempotencyKey=key, employeeId=actor, operation=op,
                                      projectKey=target, expectedVersion=ver, fields=dict(fields)))
            outcome = result["outcome"]
            if outcome == "SENT":
                rev, actual = result["remoteVersion"], result["projectKey"]
                _check(_positive(rev) and (rev > ver or (op == "REFRESH" and rev == ver)))
                _check(result["verifiedEmployeeId"] == actor and _text(actual) and (op == "CREATE" or actual == target))
                if op == "PROGRESS":
                    _check(_text(result["externalId"]))
                    if not job["verifyOnly"]:
                        _check(result["externalId"] == fields["externalId"])
                    body["externalId"] = result["externalId"]
                elif op != "DELETE":
                    p = result["project"]
                    _check(_text(p["name"]) and isinstance(p["goal"], str)
                           and p["status"] in ("PLANNED", "ACTIVE", "PAUSED", "COMPLETED", "ARCHIVED"))
                    body["project"] = {k: p[k] for k in ("name", "goal", "status")}
                body.update(outcome=outcome, verifiedEmployeeId=actor, projectKey=actual, remoteVersion=rev)
            elif outcome in ("CONFLICT", "FAILED"):
                body["outcome"] = outcome
        except Exception:
            # Uncertain outcome. Never relay vendor errors, credentials, raw response or a guessed success.
            pass
        ack = http.request("workspace/receipt", body)
        _check(ack.get("state") == body["outcome"])
        return True

    def evidence_once(self, read: Callable[[dict], dict]) -> bool:
        """Read an authorized Outlook or project-scoped WeTask excerpt as the verified employee."""
        return self._bridge.evidence_once(read)

    def list_projects_once(self, lookup: Callable[[str], tuple[str, list[dict]] | None]) -> bool:
        """Return the authenticated principal and their own WeTask projects."""
        return self._bridge.list_projects_once(lookup)

    def list_todos_once(self, lookup: Callable[[str], tuple[str, Iterable[dict]] | None]) -> bool:
        """Look up the verified employee and stream only that person's WeTask to-dos."""
        return self._bridge.list_todos_once(lookup)

    def todo_action_once(self, execute: Callable[[dict], dict], lookup: Callable[[str], dict]) -> bool:
        """Process one personal WeTask command or reconcile its key without re-executing.

        Verify the employee's current grant and use a conditional write at expectedVersion.
        A reviewed attachment arrives as attachment["data"] bytes. Return SENT only after
        confirming the entire result, including any attachment, under this idempotency key.
        """
        from ._todo_actions import process_one
        self._bridge._allow("wetask")
        _check_handler(execute)
        _check_handler(lookup)
        return process_one(self._bridge._http, execute, lookup)

    def workspace_files_once(self, execute: Callable[[dict], dict], lookup: Callable[[str], dict]) -> bool:
        """Send one reviewed team submission with 1–4 files atomically, or reconcile by key only."""
        from ._todo_actions import process_one
        self._bridge._allow("wetask")
        _check_handler(execute)
        _check_handler(lookup)
        return process_one(self._bridge._http, execute, lookup, multiple=True, team=True)

    def todo_files_once(self, execute: Callable[[dict], dict], lookup: Callable[[str], dict]) -> bool:
        """Opt in to atomic submissions of 2–4 reviewed files using one conditional write.

        Both handlers must verify the affected employee, ticket, revision and every persisted
        attachment. SENT requires attachmentSha256 in submission order. A provider that cannot
        submit a bundle atomically must not invoke this method. Never split a bundle into writes.
        """
        from ._todo_actions import process_one
        self._bridge._allow("wetask")
        _check_handler(execute)
        _check_handler(lookup)
        return process_one(self._bridge._http, execute, lookup, multiple=True)

    def check_account_once(self, verify: Callable[[str], str | None], *,
                           resume_session: Callable[[str], bool] | None = None) -> bool:
        """Verify the effective employee on the personal WeTask MCP session.

        Only a missing session (verify returns None) may request one silent
        resumption of an existing delegation for that exact employee. The
        intranet adapter owns authorization, expiry and revocation checks.
        It must return False if interaction or a new grant would be required.
        True only requests a second authoritative identity check. Neither
        callback may return credentials. The method returns whether a check
        was handled, independently of its receipt state.
        """
        if resume_session is None:
            return self._bridge.check_account_once(verify)
        # Validate both functions before a lease is consumed. A synchronous
        # wrapper may still return a coroutine or another non-contract value.
        _check_handler(verify)
        _check_handler(resume_session)

        def identity(employee: str) -> str | None:
            actual = verify(employee)
            if inspect.iscoroutine(actual):
                actual.close()
            _check(actual is None or type(actual) is str)
            return actual

        def verify_session(employee: str) -> str | None:
            actual = identity(employee)
            if actual is not None:
                return actual
            resumed = resume_session(employee)
            if inspect.iscoroutine(resumed):
                resumed.close()
            _check(type(resumed) is bool)
            return identity(employee) if resumed else None

        return self._bridge.check_account_once(verify_session)

    def ready(self) -> dict:
        self._bridge.ready()
        return {"provider": self._bridge.provider, "ready": True}

    def ingest(self, event: Meeting | CalendarEvent | Progress) -> dict:
        """Only submit normalized metadata and content verified by the intranet service."""
        bridge = self._bridge
        return {"welink": bridge.import_meeting, "outlook": bridge.sync_calendar,
                "wetask": bridge.progress}[bridge.provider](event)

    def links(self, after: str = "", size: int = 100) -> dict:
        return self._bridge.links(after, size)

    def pair_group(self, code: str, verified_employee_id: str, group_id: str, *, verified_admin: bool) -> dict:
        return self._bridge.pair_group(code, verified_employee_id, group_id, verified_admin=verified_admin)

    def share_chat(self, verified_employee_id: str, selected_text: str, *, explicit_share: bool,
                   group_id: str | None = None) -> dict:
        return self._bridge.share_chat(verified_employee_id, selected_text,
                                       explicit_share=explicit_share, group_id=group_id)

    def dispatch_once(self) -> str | None:
        _check(self._deliver is not None, "没有配置外发回调。")
        return self._bridge.dispatch_once(self._deliver)

    def reconcile_page(self, after: str = "", size: int = 100) -> Reconciliation:
        """Read one page and post verified outcomes only. Never call deliver here."""
        _check(self._lookup is not None, "没有配置只读核对回调。")
        page = self._bridge.uncertain(after, size)
        rows, cursor = page["items"], page["nextAfter"]
        _check(len(rows) <= size)
        seen = set()
        for row in rows:
            _check(isinstance(row, dict) and _positive(row.get("version")) and
                   all(_text(row.get(k)) for k in ("id", "lease", "idempotencyKey", "objectId")))
            _check(row["id"] not in seen and len(row["id"]) <= 64)
            seen.add(row["id"])
        _check(not cursor or (rows and cursor == rows[-1]["id"]))

        sent = failed = unresolved = 0
        for row in rows:
            try:
                outcome = self._lookup(row["idempotencyKey"])
            except Exception:
                outcome = None
            if not isinstance(outcome, Receipt) or outcome.outcome == "UNCERTAIN":
                unresolved += 1
                continue
            self._bridge.reconcile(row["id"], row["lease"], outcome)
            if outcome.outcome == "SENT":
                sent += 1
            else:
                failed += 1
        return Reconciliation(sent, failed, unresolved, cursor)

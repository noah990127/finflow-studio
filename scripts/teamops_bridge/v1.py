"""Stable, explicitly bound interface for an externally installed adapter.

The enterprise service owns authentication, scheduling and source checkpoints.
The SDK never discovers plugins or loads code from a path supplied in a request.
"""
from collections.abc import Callable
from dataclasses import dataclass, field
import inspect
from typing import Literal

from . import (Bridge, BridgeError, CalendarEvent, Meeting, Progress, Receipt,
               _PAYLOAD_FIELDS, _PUBLIC_JOB, __version__, _check, _positive, _text, transcript_fields)

__all__ = ["PROTOCOL", "Adapter", "BridgeError", "CalendarEvent", "Meeting",
           "Progress", "Receipt", "Reconciliation", "contract", "transcript_fields"]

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
            methods.extend(["dispatch_once", "reconcile_page"])
            if provider == "wetask":
                methods.extend(["links", "check_account_once", "list_projects_once"])
        providers[provider] = {
            "methods": methods,
            "event": schema.__name__,
            "payloadFields": sorted(_PAYLOAD_FIELDS.get(provider, ())),
            "required": sorted(schema.__required_keys__),
            "optional": sorted(schema.__optional_keys__),
        }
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

    def list_projects_once(self, lookup: Callable[[str], tuple[str, list[dict]] | None]) -> bool:
        """Return the authenticated principal and their own WeTask projects."""
        return self._bridge.list_projects_once(lookup)

    def check_account_once(self, verify: Callable[[str], str | None]) -> bool:
        """Read the effective employee from the personal WeTask MCP session."""
        return self._bridge.check_account_once(verify)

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

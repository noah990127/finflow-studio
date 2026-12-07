"""Resolve visible receipt timestamps in code, not from model-generated UTC values."""
import os
import re
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo


# Only full calendar dates are accepted. A time without a date cannot prove a
# historical receipt belongs to the current attempt. Explicit offsets take
# precedence over the browser host's local timezone.
_MONTH = r"(?:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)"
_DATE = rf"(?:\d{{4}}[-/]\d{{1,2}}[-/]\d{{1,2}}|\d{{4}}年\d{{1,2}}月\d{{1,2}}日|{_MONTH}\s+\d{{1,2}},?\s+\d{{4}})"
_TIME = re.compile(rf"(?<!\w)(?P<day>{_DATE})(?:[T\s]+)(?P<clock>\d{{1,2}}:\d{{2}}(?::\d{{2}}(?:\.\d{{1,6}})?)?)"
                   r"(?P<ampm>\s*[AP]M\b)?(?:\s*\(?(?P<zone>Z\b|(?:UTC|GMT)(?:\s*[+-]\d{1,2}(?::?\d{2})?)?|[+-]\d{2}:?\d{2})\)?)?(?![\d:])", re.I)
_MAX_CANDIDATES = 80


def browser_clock_zone():
    """Chromium launched by this worker inherits its local timezone."""
    configured = os.environ.get("TZ", "").lstrip(":")
    if configured:
        try:
            return ZoneInfo(configured)
        except (ValueError, KeyError):
            pass
    try:
        with open("/etc/localtime", "rb") as source:
            return ZoneInfo.from_file(source, key="browser-local")
    except (OSError, ValueError):
        return datetime.now().astimezone().tzinfo


def instant(value):
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.tzinfo is None:
        raise ValueError("timezone required")
    return parsed.astimezone(timezone.utc)


def _parse(match, browser_zone):
    day = match["day"].replace("年", "-").replace("月", "-").replace("日", "").replace("/", "-")
    if day[0].isdigit():
        yy, mm, dd = map(int, day.split("-"))
    else:
        month_name, dd, yy = day.replace(",", "").split()
        mm = {name: index for index, name in enumerate(
            ("jan","feb","mar","apr","may","jun","jul","aug","sep","oct","nov","dec"), 1)}[month_name[:3].lower()]
        yy, dd = int(yy), int(dd)
    clock = match["clock"].split(":")
    hour, minute = map(int, clock[:2])
    secs = float(clock[2]) if len(clock) == 3 else 0
    if match["ampm"]:
        if not 1 <= hour <= 12:
            raise ValueError("invalid 12h clock")
        hour = hour % 12 + (12 if match["ampm"].strip().lower() == "pm" else 0)
    zone = (match["zone"] or "").strip().upper().replace(" ", "")
    if zone in {"Z", "UTC", "GMT"}:
        tz = timezone.utc
    elif zone:
        offset = re.fullmatch(r"(?:UTC|GMT)?([+-])(\d{1,2})(?::?(\d{2}))?", zone)
        if not offset:
            raise ValueError("invalid offset")
        h, m = int(offset[2]), int(offset[3] or 0)
        if h>23 or m>59:
            raise ValueError("invalid offset")
        tz = timezone(timedelta(minutes=(h*60+m)*(1 if offset[1]=="+" else -1)))
    else:
        tz = browser_zone
    if tz is None:
        raise ValueError("unknown browser timezone")
    naive = datetime(yy, mm, dd, hour, minute, int(secs), round((secs%1)*1e6))
    # DST overlap/nonexistent local time cannot be uniquely bound.
    if not zone and naive.replace(tzinfo=tz,fold=0).utcoffset()!=naive.replace(tzinfo=tz,fold=1).utcoffset():
        raise ValueError("ambiguous local time")
    return naive.replace(tzinfo=tz).astimezone(timezone.utc)


@dataclass(frozen=True)
class ReceiptTime:
    ref: str
    text: str
    utc: datetime
    context: str
    precision_seconds: int


def visible_receipt_times(page_text, browser_zone=None):
    zone = browser_zone or browser_clock_zone()
    result = []
    for match in _TIME.finditer(page_text):
        try:
            when = _parse(match, zone)
        except (ValueError, KeyError, OverflowError):
            continue
        # Preserve a proximal piece of actual page evidence. The verifier must
        # choose the date belonging to the same record as the business receipt.
        context = page_text[max(0, match.start()-240):min(len(page_text), match.end()+240)]
        result.append(ReceiptTime(f"RT{len(result)+1:03}", match.group().strip(), when, context, 60 if match["clock"].count(":")==1 else 1))
        if len(result)>=_MAX_CANDIDATES:
            break
    return result


def in_attempt(record, parameters):
    try:
        start = instant(parameters.get("original_attempt_started_at") or parameters["current_attempt_started_at"])
        end = instant(parameters["original_attempt_ended_at"]) if parameters.get("original_attempt_ended_at") else datetime.now(timezone.utc)
    except (ValueError, TypeError, AttributeError, KeyError):
        return False
    # A minute-only display denotes the minute interval, not a guessed
    # exact second. It may overlap the start, but a previous minute cannot.
    return start <= end and record.utc<=end and record.utc+timedelta(seconds=record.precision_seconds)>start


def catalog(times, parameters):
    return [{"ref":t.ref,"displayed":t.text,"utc":t.utc.isoformat(),"in_attempt":in_attempt(t, parameters),
             "context":t.context} for t in times]


def resolve_time(outcome, times, parameters):
    """Select a real DOM timestamp; never trust a model-converted date alone."""
    selected = [t for t in times if t.ref==outcome.record_time_ref]
    if not selected and not outcome.record_time_ref:
        # Older verifier outputs can be migrated only when the actual quote
        # uniquely identifies a complete displayed timestamp, not its UTC guess.
        quote = " ".join(outcome.record_quote.split())
        if quote:
            selected = [t for t in times if " ".join(t.text.split()) in quote and quote in " ".join(t.context.split())]
    if len(selected)!=1:
        return "RECEIPT_TIME_REFERENCE_MISSING_OR_AMBIGUOUS"
    if not in_attempt(selected[0], parameters):
        return "RECEIPT_OUTSIDE_ATTEMPT_WINDOW"
    return ""

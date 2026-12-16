"""Issue a recurring-meeting assertion inside the trusted enterprise service only.

The caller must independently authenticate the job, tenant, host and project,
retrieve the final transcript from the authoritative provider and map participants
and speaker IDs to verified identities. Never sign desktop-supplied claims or
infer identity from speaker labels. Do not deploy this signer on workstations.
"""
from base64 import urlsafe_b64encode
from collections.abc import Callable, Sequence
from datetime import datetime
from hashlib import sha256
from inspect import iscoroutinefunction
import json
import re

from . import BridgeError, _LINE_BREAK, _check, _check_speakers

__all__ = ["sign_series"]

_USER = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
_DEVICE_ID = re.compile(r"[A-Za-z0-9_.:@-]{1,128}")
_WHEN = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,9})?"
                   r"(?:Z|[+-](?:(?:0[0-9]|1[0-7]):[0-5][0-9]|18:00))")


def _text(value: str, units: int) -> bool:
    if type(value) is not str or not 0 < len(value) <= units or not value.strip() or "\0" in value:
        return False
    try:
        return len(value.encode("utf-16-le")) <= units * 2
    except UnicodeError:
        return False


def _encode(value: bytes) -> bytes:
    return urlsafe_b64encode(value).rstrip(b"=")


def sign_series(*, sign: Callable[[bytes], bytes], tenant: str, host: str, job_id: str,
                meeting_id: str, series_id: str, held_at: str, title: str, transcript: str,
                participants: Sequence[str], verified_host_lines: Sequence[int], project_id: str | None = None,
                verified_speaker_lines: dict[str, list[int]] | None = None) -> str:
    """Sign verified metadata and the SHA-256 of the exact UTF-8 transcript.

    Supply a synchronous pure Ed25519 signer (e.g. an HSM callback). Only the
    encoded claims reach it. Use workbench usernames for host and participants.
    Number verified host utterances from 1, counting blank lines. Leave the
    assertion out of the import entirely when provenance is uncertain.
    """
    _check(callable(sign) and not iscoroutinefunction(sign), "请配置企业 Ed25519 签名程序。")
    _check(_text(tenant, 64) and re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9._-]*", tenant)
           and type(host) is str and _USER.fullmatch(host)
           and _text(job_id, 64) and re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9._-]*", job_id),
           "组织、主持人或任务编号无效。")
    _check(all(type(value) is str and _DEVICE_ID.fullmatch(value) and value not in (".", "..")
               for value in (meeting_id, series_id)), "会议或周期编号无效。")
    _check(_text(title, 200) and not re.search(r"[\x00-\x1f\x7f-\x9f]", title), "会议标题无效。")
    _check(type(held_at) is str and _WHEN.fullmatch(held_at), "会议时间格式无效。")
    try:
        datetime.fromisoformat(held_at)
    except ValueError:
        raise BridgeError("会议时间无效。") from None

    _check(type(participants) in (list, tuple) and 1 <= len(participants) <= 1000, "请核对参会人列表。")
    people = list(participants)
    _check(all(type(user) is str and _USER.fullmatch(user) for user in people)
           and len(set(people)) == len(people), "参会人账号无效或重复。")
    _check(_text(transcript, 60_000), "请核对最终转写的内容或长度。")
    delegated = project_id is not None or verified_speaker_lines is not None
    _check(type(verified_host_lines) in (list, tuple) and len(verified_host_lines) <= 5000
           and (verified_host_lines or delegated),
           "请提供经过核验的主持人发言行号。")
    lines = list(verified_host_lines)
    raw = _LINE_BREAK.split(transcript.removeprefix("\ufeff"))
    _check(all(type(i) is int and 1 <= i <= len(raw) and raw[i - 1].strip() for i in lines)
           and len(set(lines)) == len(lines), "主持人行号无效、重复或指向空行。")

    claims = dict(version=1, tenant=tenant, host=host, jobId=job_id, meetingId=meeting_id,
                  seriesId=series_id, heldAt=held_at, title=title,
                  transcriptSha256=sha256(transcript.encode("utf-8")).hexdigest(),
                  participants=people, verifiedHostLines=lines)
    if delegated:
        _check(_text(project_id, 64) and re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9._-]*", project_id),
               "请核对项目编号。")
        _check_speakers(verified_speaker_lines, project_id, host, people, lines, raw)
        claims.update(version=2, projectId=project_id, verifiedSpeakerLines=verified_speaker_lines)
    payload = _encode(json.dumps(claims, separators=(",", ":"), ensure_ascii=False).encode("utf-8"))
    # One dot and the 86 unpadded base64url characters of an Ed25519 signature.
    _check(len(payload) + 87 <= 65_536, "会议签名凭据超过协议上限。")
    try:
        signature = sign(payload)
    except Exception:
        raise BridgeError("企业签名失败，请检查签名服务。") from None
    _check(type(signature) is bytes and len(signature) == 64, "企业签名格式无效。")
    return (payload + b"." + _encode(signature)).decode("ascii")

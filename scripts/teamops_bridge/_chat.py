"""WeLink group pairing and one-shot handoff. Never fetch or persist chat history."""
from base64 import b64decode, b64encode
from datetime import UTC, datetime
import re
import secrets
from urllib.parse import urlencode
from uuid import UUID

from ._transport import BridgeError, Transport


def _b64(value: bytes) -> str:
    return b64encode(value).decode("ascii")


def _identifier(value: str) -> bool:
    return (type(value) is str and re.fullmatch(r"[^\s\x00-\x1f\x7f-\x9f\ud800-\udfff]{1,256}", value) is not None
            and len(value.encode("utf-16-le")) <= 512)


def _project(response: dict) -> str:
    project_id = response.get("projectId")
    if not _identifier(project_id):
        raise BridgeError("未确认项目关联，请在工作台核对。")
    return project_id


def pair(http: Transport, code: str, employee_id: str, group_id: str) -> dict:
    if not _identifier(employee_id) or not _identifier(group_id):
        raise BridgeError("请核验申请人工号和群标识。")
    if type(code) is not str or not re.fullmatch(r"[A-Za-z0-9_-]{32}", code):
        raise BridgeError("配对码格式无效。")
    response = http.request("pair", {
        "code": code, "employeeId": employee_id, "groupId": group_id, "verifiedAdmin": True,
    })
    return {"projectId": _project(response)}


def relay(http: Transport, employee_id: str, selected_text: str, group_id: str | None) -> dict:
    if not _identifier(employee_id) or (group_id is not None and not _identifier(group_id)):
        raise BridgeError("请核验发送人工号和来源群标识。")
    if type(selected_text) is not str or len(selected_text) > 8192 or not selected_text.strip():
        raise BridgeError("请选择非空文字，最多 8192 个 UTF-8 字节。")
    try:
        query = urlencode({"employeeId": employee_id})
        text = selected_text.encode("utf-8")
    except UnicodeError:
        raise BridgeError("工号和所选文字必须是有效的 UTF-8。") from None
    if len(text) > 8192:
        raise BridgeError("所选文字超过 8192 个 UTF-8 字节。")

    # Do not make crypto a dependency of the normal meeting or dispatch paths.
    try:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import padding, rsa
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    except ImportError:
        raise BridgeError("转交聊天片段需要安装公司批准的 cryptography 包。") from None

    slot = http.request("chat-key?" + query)
    try:
        transfer_id = slot["id"]
        transfer_uuid = UUID(transfer_id)
        expiry = datetime.fromisoformat(slot["expiresAt"])
        if (transfer_uuid.version != 4 or str(transfer_uuid) != transfer_id
                or expiry.tzinfo is None or expiry <= datetime.now(UTC)):
            raise ValueError()
        encoded_key = slot["publicKey"]
        if not isinstance(encoded_key, str) or len(encoded_key) > 512:
            raise ValueError()
        der = b64decode(encoded_key, validate=True)
        key = serialization.load_der_public_key(der)
        if not isinstance(key, rsa.RSAPublicKey) or key.key_size != 2048:
            raise ValueError()
        numbers = key.public_numbers()
        canonical = key.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        if numbers.e != 65537 or numbers.n % 2 == 0 or _b64(canonical) != encoded_key:
            raise ValueError()
        session_key = AESGCM.generate_key(bit_length=256)
        iv = secrets.token_bytes(12)
        encrypted = AESGCM(session_key).encrypt(iv, text, transfer_id.encode("utf-8"))
        wrapped = key.encrypt(session_key, padding.OAEP(mgf=padding.MGF1(hashes.SHA256()),
                                                        algorithm=hashes.SHA256(), label=None))
    except Exception:
        # Provider values and crypto library errors must not appear in logs.
        raise BridgeError("接收窗口无效、已过期或加密失败。") from None

    transfer = {
        "employeeId": employee_id, "id": transfer_id, "explicitShare": True,
        "wrappedKey": _b64(wrapped), "iv": _b64(iv), "ciphertext": _b64(encrypted),
    }
    if group_id is not None:
        transfer["groupId"] = group_id
    status = http.request("chat-transfer", transfer)
    if status.get("state") != "READY":
        raise BridgeError("尚未确认转交结果，请查看接收窗口。")
    if group_id is not None:
        return {"state": "READY", "projectId": _project(status)}
    return {"state": "READY"}

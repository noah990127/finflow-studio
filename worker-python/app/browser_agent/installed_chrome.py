"""Windows Lite desktop helper. Never use PATH, App Paths, or a remote browser."""
import ctypes as c
from pathlib import Path
import sys
import uuid

# FOLDERID_ProgramFilesX64, FOLDERID_ProgramFilesX86 and FOLDERID_LocalAppData
FOLDERS = ("6D809377-6AF0-444B-8957-A3773F02200E", "7C5A40EF-A0FB-4BFC-874A-C0F2E0B9FA8E",
           "F1B32785-6FBA-4FCF-9D55-7B8E7F157091")


def _known_folder(folder):
    value = c.c_wchar_p()
    if c.windll.shell32.SHGetKnownFolderPath(uuid.UUID(folder).bytes_le, 0, None, c.byref(value)):
        return None
    try:
        return Path(value.value)
    finally:
        c.windll.ole32.CoTaskMemFree(value)


def _trusted_chrome(path):
    # WinVerifyTrust with WINTRUST_ACTION_GENERIC_VERIFY_V2. No prompts,
    # certificate downloads or dependency on the Studio server.
    ptr, uint = c.c_void_p, c.c_uint32

    class FileInfo(c.Structure):
        _fields_ = [("size", uint), ("name", c.c_wchar_p), ("handle", ptr), ("subject", ptr)]

    class TrustData(c.Structure):
        _fields_ = [("size", uint), ("policy", ptr), ("sip", ptr), ("ui", uint),
                    ("revocation", uint), ("choice", uint), ("file", ptr), ("action", uint),
                    ("state", ptr), ("url", ptr), ("flags", uint), ("context", uint), ("signature", ptr)]

    info = FileInfo(c.sizeof(FileInfo), str(path))
    data = TrustData(size=c.sizeof(TrustData), ui=2, choice=1, file=c.addressof(info), flags=0x1000)
    action = uuid.UUID("00AAC56B-CD44-11D0-8CC2-00C04FC295EE").bytes_le
    if c.windll.wintrust.WinVerifyTrust(ptr(-1), action, c.byref(data)) != 0:
        return False
    # Check the signed version resource, independent of the Windows UI language.
    version = c.windll.version
    size = version.GetFileVersionInfoSizeW(str(path), None)
    if not 0 < size <= 2**20:
        return False
    block = c.create_string_buffer(size)
    if not version.GetFileVersionInfoW(str(path), 0, size, block):
        return False

    def query(key):
        value, length = ptr(), uint()
        if version.VerQueryValueW(block, key, c.byref(value), c.byref(length)):
            return value.value, length.value
        return None, 0

    table, length = query(r"\VarFileInfo\Translation")
    if not table or length < 4:
        return False
    lang, code = (c.c_uint16 * 2).from_address(table)
    for key, expected in (("CompanyName", "Google LLC"), ("ProductName", "Google Chrome")):
        value, length = query(f"\\StringFileInfo\\{lang:04x}{code:04x}\\{key}")
        if not value or length != len(expected)+1 or c.wstring_at(value, length-1) != expected:
            return False
    return True


def resolve_chrome():
    if sys.platform == "win32":
        for folder in FOLDERS:
            try:
                base = _known_folder(folder)
                if base is None or not base.is_absolute() or len(base.drive) != 2:
                    continue
                candidate = base/"Google/Chrome/Application/chrome.exe"
                if (candidate.is_file() and candidate.resolve(strict=True) == candidate
                        and _trusted_chrome(candidate)):
                    return candidate
            except (OSError, RuntimeError):
                continue
    raise FileNotFoundError("未找到通过本机签名验证的 Google Chrome，请使用完整版。")

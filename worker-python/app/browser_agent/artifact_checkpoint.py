"""Owner-scoped, atomic retention of completed generated files."""
import contextvars
import json
import os
import tempfile
from pathlib import Path

checkpoint_files = contextvars.ContextVar("browser_artifact_checkpoint", default=None)


def save_files(path: Path, owner: str, files: list):
    payload = json.dumps({"owner": owner, "files": files}, ensure_ascii=False)
    fd, temporary = tempfile.mkstemp(prefix=".artifact-", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            stream.write(payload)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def load_files(path: Path, owner: str):
    if not path.exists():
        return []
    data = json.loads(path.read_text(encoding="utf-8"))
    if data.get("owner") != owner:
        raise ValueError("Task not found")
    return data["files"]

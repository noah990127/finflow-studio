import json
import os
from pathlib import Path
import secrets
import subprocess
import sys

import pytest

from app.agent.opencode_runtime import configured_providers
from app.config import Settings, settings
from app.llm import llm


@pytest.fixture(autouse=True)
def isolated_settings(monkeypatch):
    for name in list(os.environ):
        if name.upper().startswith(("OPENAI_", "DEEPSEEK_", "FIXED_MODEL_")):
            monkeypatch.delenv(name)


@pytest.mark.parametrize("provider,model_key,expected", [
    ("OPENAI", "OPENAI_MODEL", "codex"),
    ("DEEPSEEK", "DEEPSEEK_CHAT_MODEL", "deepseek"),
])
def test_file_key_loads_at_startup_and_stays_out_of_model_snapshot(tmp_path, provider, model_key, expected):
    path = tmp_path / "private-location"
    key = secrets.token_urlsafe(40)
    path.write_bytes(key.encode() + b"\r\n")
    env = {
        "PATH": os.defpath, "FIXED_MODEL_PROVIDER": provider.lower(),
        provider + "_API_KEY_FILE": str(path), provider + "_API_KEY": "",
        provider + "_BASE_URL": "https://model.example.net/v1", model_key: "approved",
        "PYTHONPATH": str(Path(__file__).resolve().parents[1]),
    }
    result = subprocess.run(
        [sys.executable, "-B", "-c",
         "from app.fixed_work import model_snapshot; import json; print(json.dumps(model_snapshot()))"],
        env=env, cwd=tmp_path, capture_output=True, text=True, timeout=30,
    )
    assert key not in result.stderr + result.stdout and str(path) not in result.stderr + result.stdout
    assert result.returncode == 0
    snapshot = json.loads(result.stdout)
    assert snapshot["provider"] == expected and snapshot["model"] == "approved"
    assert snapshot["baseUrl"] == env[provider + "_BASE_URL"] and snapshot["tools"] == []


@pytest.mark.parametrize("ending", [b"", b"\n", b"\r\n"])
def test_rotation_is_explicit_and_repr_dump_and_cli_hide_secrets(tmp_path, monkeypatch, ending):
    key = secrets.token_urlsafe(40)
    path = tmp_path / "do-not-log"
    path.write_bytes(key.encode() + ending)
    monkeypatch.setenv("OPENAI_API_KEY_FILE", str(path))
    monkeypatch.setenv("OPENAI_BASE_URL", "https://model.example.net/v1")
    monkeypatch.setenv("OPENAI_MODEL", "internal")
    monkeypatch.setenv("CODEX_HOME", str(tmp_path / "empty-home"))
    initial = Settings(_env_file=None)
    assert initial.openai_api_key == key
    assert "OPENAI_API_KEY" not in os.environ
    assert "OPENAI_API_KEY_FILE" not in llm._codex_cli_environment(tmp_path)
    public = repr(initial) + str(initial.model_dump()) + initial.model_dump_json()
    assert key not in public and str(path) not in public
    path.write_bytes(b"rotated")
    assert initial.openai_api_key == key
    assert Settings(_env_file=None).openai_api_key == "rotated"


def test_legacy_inline_and_empty_defaults(tmp_path):
    assert Settings(_env_file=None).openai_api_key == ""
    path = tmp_path / "deployment.env"
    secret = secrets.token_urlsafe(40)
    path.write_text(f"OPENAI_API_KEY={secret}\nDEEPSEEK_API_KEY={secret}\n")
    cfg = Settings(_env_file=path)
    assert cfg.openai_api_key == cfg.deepseek_api_key == secret
    assert secret not in repr(cfg) + cfg.model_dump_json()


def test_conflicting_keys_do_not_disclose_either_value(tmp_path, monkeypatch):
    path = tmp_path / "private-key"
    file_value, inline = secrets.token_urlsafe(), secrets.token_urlsafe()
    path.write_text(file_value)
    monkeypatch.setenv("DEEPSEEK_API_KEY", inline)
    monkeypatch.setenv("DEEPSEEK_API_KEY_FILE", str(path))
    with pytest.raises(RuntimeError, match="DEEPSEEK_API_KEY_FILE") as error:
        Settings(_env_file=None)
    assert not any(value in repr(error.value) for value in (file_value, inline, str(path)))


@pytest.mark.parametrize("content", [
    None, b"", b"  ", b"one\ntwo", b"one\n\n", b"Bearer token", b"one\rtwo", b"key\x00",
    b"\xfd", b"a" * 8193, b"\x7f",
])
def test_bad_file_refuses_startup_without_secret_or_path(tmp_path, content):
    path = tmp_path / "sensitive-location"
    if content is not None:
        path.write_bytes(content)
    with pytest.raises(RuntimeError, match="OPENAI_API_KEY_FILE") as exc:
        Settings(_env_file=None, openai_api_key_file=str(path),
                 openai_base_url="https://model.example.net", openai_model="internal")
    assert str(path) not in str(exc.value)
    assert exc.value.__context__ is None


def test_relative_non_regular_and_invalid_paths(tmp_path):
    paths = ["key", str(tmp_path), "/a\x00b"]
    if hasattr(os, "mkfifo"):
        pipe = tmp_path / "not-a-key"
        os.mkfifo(pipe)
        paths.append(str(pipe))
    for path in paths:
        with pytest.raises(RuntimeError, match="DEEPSEEK_API_KEY_FILE"):
            Settings(_env_file=None, deepseek_api_key_file=path,
                     deepseek_base_url="https://model.example.net", deepseek_chat_model="test")


def test_projected_secret_at_exact_byte_limit(tmp_path):
    secret = tmp_path / "token"
    secret.write_bytes(b"x" * 8192 + b"\r\n")
    mount = tmp_path / "mounted"
    mount.symlink_to(secret)
    cfg = Settings(_env_file=None, openai_api_key_file=str(mount),
                   openai_base_url="https://model.example.net", openai_model="internal")
    assert len(cfg.openai_api_key) == 8192


@pytest.mark.parametrize("address", [
    None, "http://model.example.net", "https://name:key@host", "https://model.example.net/?token",
    "https://user@host", "https://@host", "https://host#frag", "https://host:bad", "https://host:0",
    "https://host/\\other", "https://ho st", "https://host\n",
])
def test_file_requires_explicit_model_and_safe_address(tmp_path, address):
    path = tmp_path / "key"
    path.write_text("value")
    opts = {} if address is None else dict(openai_base_url=address)
    with pytest.raises(RuntimeError, match="OPENAI_BASE_URL"):
        Settings(_env_file=None, openai_model="test", openai_api_key_file=str(path), **opts)
    with pytest.raises(RuntimeError, match="OPENAI_MODEL"):
        Settings(_env_file=None, openai_base_url="https://model.example.net", openai_api_key_file=str(path))


def test_opencode_file_key_never_copied_to_unrelated_endpoint(monkeypatch):
    key = secrets.token_urlsafe()
    target = "https://model.example.net/v1"
    monkeypatch.setattr(settings, "opencode_model", "deepseek/internal")
    monkeypatch.setattr(settings, "deepseek_api_key", key)
    monkeypatch.setattr(settings, "deepseek_api_key_file", "/run/secrets/key")
    monkeypatch.setattr(settings, "deepseek_base_url", target)
    for options in ({}, {"baseURL": "https://other.example.net"}):
        with pytest.raises(RuntimeError, match="baseURL"):
            configured_providers({"provider": {"deepseek": {"options": options}}})
    original = {"provider": {"deepseek": {"options": {"baseURL": target}}}}
    assert configured_providers(original)["deepseek"]["options"]["apiKey"] == key
    assert key not in str(original)


def test_offline_check_requires_matching_approval_for_network_probe(tmp_path):
    import socket
    key = secrets.token_urlsafe()
    key_file = tmp_path / "protected-location"
    key_file.write_text(key)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        listener.setblocking(False)
        address = f"http://127.0.0.1:{listener.getsockname()[1]}/gateway"
        env = dict(PATH=os.defpath, PYTHONPATH=str(Path(__file__).resolve().parents[1]),
                   FIXED_MODEL_PROVIDER="openai", OPENAI_BASE_URL=address, OPENAI_MODEL="approved",
                   OPENAI_API_KEY_FILE=str(key_file))

        def check(*flags):
            run = subprocess.run([sys.executable, "-B", "-m", "app.check_model", *flags],
                                 cwd=tmp_path, env=env, capture_output=True, text=True, timeout=15)
            assert not any(word in run.stdout + run.stderr for word in (address, key, str(key_file)))
            return run.returncode, run.stdout

        code, payload = check()
        assert code == 0 and json.loads(payload) == {"ok": True, "stage": "configuration", "provider": "openai"}
        assert check("--probe")[0] == 2
        code, payload = check("--probe", "--expected-base-url", address + "/")
        assert code == 1 and json.loads(payload)["stage"] == "base_url_mismatch"
        key_file.unlink()
        code, payload = check("--probe", "--expected-base-url", address)
        assert code == 1 and json.loads(payload) == {"ok": False, "stage": "configuration"}
        with pytest.raises(BlockingIOError):
            listener.accept()

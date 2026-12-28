import os
import re
import stat
from pathlib import Path
from typing import Literal, Self
from urllib.parse import urlsplit

from pydantic import AliasChoices, Field, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


def _read_key(name: str, path: str) -> str:
    # Read the opened descriptor, including mounted secret files whose path is a symlink.
    # Bound reads and avoid waiting for a writer if a pipe is configured by mistake.
    try:
        if not Path(path).is_absolute():
            raise ValueError
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_NONBLOCK", 0) | getattr(os, "O_BINARY", 0))
        try:
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or not 0 < info.st_size <= 8194:
                raise ValueError
            data = os.read(fd, 8195)
        finally:
            os.close(fd)
        match = re.fullmatch(rb"([\x21-\x7e]{1,8192})(?:\r?\n)?", data)
        if match and len(data) == info.st_size:
            return match.group(1).decode("ascii")
    except (OSError, ValueError):
        pass
    # File exceptions and validation inputs can include private paths or credential bytes.
    raise RuntimeError(f"{name}_FILE 必须指向可读的绝对路径普通文件，内容为单行 1 至 8192 字节的可打印 ASCII 密钥，不含空格")


def valid_model_gateway(value: str) -> bool:
    try:
        url = urlsplit(value)
        return bool(
            url.hostname and url.username is None and url.port != 0
            and not any(c in value for c in "\\?#")
            and all(c.isprintable() and not c.isspace() for c in value)
            and (url.scheme == "https" or
                 (url.scheme == "http" and url.hostname in {"localhost", "127.0.0.1", "::1"}))
        )
    except ValueError:
        return False


class Settings(BaseSettings):
    service_name: str = "finbtp-worker"
    llm_provider: str = Field(default="codex", validation_alias=AliasChoices("FINFLOW_LLM_PROVIDER", "LLM_PROVIDER"))
    openai_api_key: str = Field(default="", repr=False, exclude=True)
    openai_api_key_file: str = Field(default="", repr=False, exclude=True)
    openai_base_url: str = "https://api.openai.com/v1"
    openai_model: str = "gpt-5.6-sol"
    openai_reasoning_effort: Literal["low", "medium", "high", "xhigh"] = "low"
    openai_max_output_tokens: int = 2500
    codex_cli_path: str = ""
    # Empty means: inherit the desktop Codex default model when local config exists.
    codex_cli_model: str = ""
    codex_cli_reasoning_effort: Literal["low", "medium", "high", "xhigh"] = "low"
    codex_cli_force_http: bool = False
    codex_cli_timeout_seconds: float = 240.0
    # Fixed, tool-free reports have a separate idle and absolute budget.
    fixed_model_provider: Literal["auto", "openai", "deepseek"] = "auto"
    fixed_model_thinking: Literal["disabled", "low", "high"] = "disabled"
    fixed_model_first_token_seconds: float = Field(default=45.0, gt=0)
    fixed_model_idle_seconds: float = Field(default=60.0, gt=0)
    fixed_model_total_seconds: float = Field(default=240.0, gt=0)
    fixed_model_max_output_tokens: int = Field(default=12000, gt=0, le=32000)
    deepseek_api_key: str = Field(default="", repr=False, exclude=True)
    deepseek_api_key_file: str = Field(default="", repr=False, exclude=True)
    deepseek_base_url: str = "https://api.deepseek.com"
    deepseek_chat_model: str = "deepseek-v4-flash"
    max_upload_bytes: int = 500 * 1024 * 1024
    max_transform_input_bytes: int = 100 * 1024 * 1024 * 1024
    knowledge_chunk_chars: int = 1200
    knowledge_chunk_overlap: int = 150
    request_timeout_seconds: float = 60.0
    llm_max_attempts: int = 2
    llm_retry_base_seconds: float = 1.0
    whisper_model: str = "small"
    whisper_device: str = "cpu"
    whisper_compute_type: str = "int8"
    agent_enabled: bool = True
    agent_runtime: Literal["deep-agents", "codex-cli", "opencode"] = "codex-cli"
    opencode_cli_path: str = "opencode"
    opencode_model: str = ""
    opencode_provider_config: str = ""
    agent_skills_dir: str = "skills"
    agent_mcp_config: str = ""
    agent_mcp_allowed_tools: str = ""
    agent_max_steps: int = 10
    agent_max_tool_calls: int = 80
    agent_task_timeout_seconds: int = 900
    research_search_provider: Literal["searxng"] = "searxng"
    research_searxng_url: str = ""
    research_searxng_engines: str = "sogou,bing,baidu,brave,duckduckgo"
    research_search_connect_timeout_seconds: float = 5.0
    research_search_timeout_seconds: float = 15.0
    research_allowed_domains: str = ""
    research_max_download_bytes: int = 10 * 1024 * 1024
    research_discover_timeout_seconds: float = 45.0
    model_config = SettingsConfigDict(env_file=".env", extra="ignore", hide_input_in_errors=True)

    _explicit_runtime: bool = False

    def model_post_init(self, __context) -> None:
        self._explicit_runtime = "agent_runtime" in self.model_fields_set

    @property
    def explicit_runtime(self) -> bool:
        return self._explicit_runtime

    @model_validator(mode="after")
    def load_model_keys(self) -> Self:
        # Do not populate os.environ. Legacy inline keys still follow the previous settings.
        for provider, model in (("openai", "openai_model"), ("deepseek", "deepseek_chat_model")):
            key = f"{provider}_api_key"
            path = getattr(self, key + "_file")
            if not path:
                continue
            if getattr(self, key):
                raise RuntimeError(f"{key.upper()} 和 {key.upper()}_FILE 不能同时配置")
            base = f"{provider}_base_url"
            if (not {base, model} <= self.model_fields_set or not valid_model_gateway(getattr(self, base))
                    or not getattr(self, model).strip()):
                raise RuntimeError(f"{key.upper()}_FILE 需显式配置有效的 {base.upper()} 与 {model.upper()}")
            setattr(self, key, _read_key(key.upper(), path))
        return self


settings = Settings()

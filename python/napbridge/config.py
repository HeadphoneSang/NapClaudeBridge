from __future__ import annotations

import tomllib
from dataclasses import dataclass, field
from pathlib import Path


BASE_DIR = Path(__file__).resolve().parent.parent
DEFAULT_SYSTEM_PROMPT = (
    "你正在通过 QQ 与用户对话，用户的消息会以 [QQ私聊] 或 [QQ群聊] 开头。\n"
    "请直接、简洁地用中文纯文本回答，QQ 不渲染 Markdown 表格或标题，避免使用它们。"
)


class ConfigError(Exception):
    """配置文件有问题。"""


@dataclass
class Config:
    # [bridge]
    mode: str = "http"
    http_listen_host: str = "127.0.0.1"
    http_listen_port: int = 8765
    http_path: str = "/napcat"
    webhook_token: str = ""
    ws_url: str = "ws://127.0.0.1:3001"
    ws_token: str = ""
    # [napcat]
    napcat_api_url: str = "http://127.0.0.1:3000"
    napcat_token: str = ""
    # [access]
    allowed_users: list[int] = field(default_factory=list)
    allowed_groups: list[int] = field(default_factory=list)
    group_require_at: bool = True
    trigger_prefix: str = ""
    # [claude]
    claude_bin: list[str] = field(default_factory=lambda: ["claude"])
    claude_cwd: str = str(BASE_DIR)
    claude_model: str = ""
    claude_permission_mode: str = "acceptEdits"
    claude_allowed_tools: list[str] = field(
        default_factory=lambda: ["Read", "Grep", "Glob", "WebSearch", "WebFetch"]
    )
    claude_disallowed_tools: list[str] = field(default_factory=list)
    claude_append_system_prompt: str = DEFAULT_SYSTEM_PROMPT
    claude_max_turns: int = 0
    claude_timeout_seconds: int = 900
    claude_extra_args: list[str] = field(default_factory=list)
    # [reply]
    max_chunk_chars: int = 1500
    working_notice_after_seconds: int = 20
    # [storage]
    sessions_file: str = str(BASE_DIR / "data" / "sessions.json")
    log_file: str = str(BASE_DIR / "logs" / "bridge.log")


def _int_list(value, name: str) -> list[int]:
    if value is None:
        return []
    if not isinstance(value, list):
        raise ConfigError(f"{name} 必须是数组，例如 [123456789]")
    try:
        return [int(x) for x in value]
    except (TypeError, ValueError) as exc:
        raise ConfigError(f"{name} 里只能是 QQ 号/群号整数") from exc


def _str_list(value, name: str) -> list[str]:
    if value is None:
        return []
    if not isinstance(value, list):
        raise ConfigError(f"{name} 必须是数组")
    return [str(x) for x in value]


def _resolve_path(base: Path, value: str) -> str:
    p = Path(value).expanduser()
    return str(p if p.is_absolute() else (base / p).resolve())


def load_config(path: Path) -> Config:
    if not path.exists():
        raise ConfigError(f"找不到配置文件：{path}")
    try:
        raw = tomllib.loads(path.read_text(encoding="utf-8"))
    except tomllib.TOMLDecodeError as exc:
        raise ConfigError(f"配置文件 {path} 格式错误：{exc}") from exc

    base = path.resolve().parent
    b = raw.get("bridge", {})
    n = raw.get("napcat", {})
    a = raw.get("access", {})
    c = raw.get("claude", {})
    r = raw.get("reply", {})
    s = raw.get("storage", {})

    cbin = c.get("bin", "claude")
    if isinstance(cbin, str):
        claude_bin = [cbin]
    elif isinstance(cbin, list) and cbin:
        claude_bin = [str(x) for x in cbin]
    else:
        raise ConfigError("[claude] bin 必须是字符串或非空数组")

    cfg = Config(
        mode=str(b.get("mode", "http")).strip().lower(),
        http_listen_host=str(b.get("http_listen_host", "127.0.0.1")),
        http_listen_port=int(b.get("http_listen_port", 8765)),
        http_path=str(b.get("http_path", "/napcat")),
        webhook_token=str(b.get("webhook_token", "")),
        ws_url=str(b.get("ws_url", "ws://127.0.0.1:3001")),
        ws_token=str(b.get("ws_token", "")),
        napcat_api_url=str(n.get("api_url", "http://127.0.0.1:3000")),
        napcat_token=str(n.get("token", "")),
        allowed_users=_int_list(a.get("allowed_users"), "[access] allowed_users"),
        allowed_groups=_int_list(a.get("allowed_groups"), "[access] allowed_groups"),
        group_require_at=bool(a.get("group_require_at", True)),
        trigger_prefix=str(a.get("trigger_prefix", "")),
        claude_bin=claude_bin,
        claude_cwd=_resolve_path(base, str(c.get("cwd", str(base)))),
        claude_model=str(c.get("model", "")),
        claude_permission_mode=str(c.get("permission_mode", "acceptEdits")),
        claude_allowed_tools=_str_list(c.get("allowed_tools"), "[claude] allowed_tools"),
        claude_disallowed_tools=_str_list(c.get("disallowed_tools"), "[claude] disallowed_tools"),
        claude_append_system_prompt=str(
            c.get("append_system_prompt", DEFAULT_SYSTEM_PROMPT)
        ),
        claude_max_turns=int(c.get("max_turns", 0)),
        claude_timeout_seconds=int(c.get("timeout_seconds", 900)),
        claude_extra_args=_str_list(c.get("extra_args"), "[claude] extra_args"),
        max_chunk_chars=int(r.get("max_chunk_chars", 1500)),
        working_notice_after_seconds=int(r.get("working_notice_after_seconds", 20)),
        sessions_file=_resolve_path(base, str(s.get("sessions_file", "data/sessions.json"))),
        log_file=_resolve_path(base, str(s.get("log_file", "logs/bridge.log"))),
    )

    if cfg.mode not in ("http", "ws"):
        raise ConfigError('[bridge] mode 只能是 "http" 或 "ws"')
    if cfg.mode == "ws":
        try:
            import websockets  # noqa: F401
        except ImportError as exc:
            raise ConfigError('mode = "ws" 需要 websockets 库：python -m pip install websockets') from exc

    valid_modes = {"acceptEdits", "auto", "bypassPermissions", "manual", "dontAsk", "plan"}
    if cfg.claude_permission_mode not in valid_modes:
        raise ConfigError(
            f"[claude] permission_mode={cfg.claude_permission_mode!r} 无效，可选：{', '.join(sorted(valid_modes))}"
        )
    return cfg

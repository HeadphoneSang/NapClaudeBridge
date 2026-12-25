#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
cc-napcat: NapCat (OneBot 11) <-> Claude Code 桥接程序。

数据流:
    QQ -> NapCat -> (HTTP POST 上报 / WebSocket) -> bridge.py
       -> claude -p (Claude Code 无头模式) -> bridge.py
       -> NapCat 发送消息 API -> QQ

运行:
    python bridge.py                       # 默认读取同目录 config.toml
    python bridge.py --config other.toml   # 指定配置文件

只依赖 Python 标准库；仅 mode = "ws" 时需要 pip install websockets。
"""
from __future__ import annotations

import argparse
import asyncio
import hmac
import json
import logging
import os
import queue
import re
import subprocess
import sys
import threading
import time
import tomllib
import urllib.error
import urllib.request
import uuid
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from logging.handlers import RotatingFileHandler
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

BASE_DIR = Path(__file__).resolve().parent
log = logging.getLogger("bridge")

# Claude Code 设置了这些环境变量来表示“自己正跑在另一个 Claude Code 会话里”。
# 桥接程序启动 claude 子进程时要清掉，否则可能出现嵌套会话限制。
NESTED_SESSION_ENV_VARS = (
    "CLAUDECODE",
    "CLAUDE_CODE_ENTRYPOINT",
    "CLAUDE_CODE_SESSION_ID",
    "CLAUDE_CODE_CHILD_SESSION",
    "CLAUDE_CODE_SESSION_ATTENDED",
    "CLAUDE_CODE_MESSAGING_SOCKET",
)

DEFAULT_SYSTEM_PROMPT = (
    "你正在通过 QQ 与用户对话，用户的消息会以 [QQ私聊] 或 [QQ群聊] 开头。\n"
    "请直接、简洁地用中文纯文本回答，QQ 不渲染 Markdown 表格或标题，避免使用它们。"
)

HELP_TEXT = (
    "可用命令（整条消息只发命令本身）：\n"
    "/reset 或 /重置 —— 清空当前会话上下文，重新开始\n"
    "/help 或 /帮助 —— 显示本帮助\n"
    "/ping —— 检查机器人是否在线\n"
    "/id —— 查看自己的 QQ 号和当前会话标识\n"
    "其他消息会交给 Claude Code 处理。"
)

COMMAND_ALIASES = {
    "/reset": "reset",
    "/new": "reset",
    "/重置": "reset",
    "/新会话": "reset",
    "/清空上下文": "reset",
    "/help": "help",
    "/帮助": "help",
    "/ping": "ping",
    "/id": "id",
}


class ConfigError(Exception):
    """配置文件有问题。"""


# --------------------------------------------------------------------------- #
# 配置
# --------------------------------------------------------------------------- #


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


# --------------------------------------------------------------------------- #
# OneBot 11 事件解析
# --------------------------------------------------------------------------- #

_CQ_RE = re.compile(r"\[CQ:([a-zA-Z_]+)((?:,[^\]]*)?)\]")


@dataclass
class IncomingMessage:
    kind: str  # "private" | "group"
    user_id: int
    group_id: int | None
    self_id: int
    nickname: str
    card: str
    text: str
    mentions_self: bool
    message_id: int | None = None

    @property
    def conv_key(self) -> str:
        if self.kind == "private":
            return f"private:{self.user_id}"
        return f"group:{self.group_id}"

    @property
    def sender_name(self) -> str:
        return self.card or self.nickname or str(self.user_id)

    @property
    def reply_target(self) -> int:
        return self.user_id if self.kind == "private" else int(self.group_id or 0)


def _cq_unescape(text: str) -> str:
    return (
        text.replace("&amp;", "&")
        .replace("&#91;", "[")
        .replace("&#93;", "]")
        .replace("&#44;", ",")
    )


def _extract_text_from_array(segments: list, self_id: int) -> tuple[str, bool]:
    parts: list[str] = []
    mentions_self = False
    for seg in segments:
        if not isinstance(seg, dict):
            continue
        seg_type = seg.get("type")
        data = seg.get("data") or {}
        if seg_type == "text":
            parts.append(str(data.get("text", "")))
        elif seg_type == "at":
            qq = str(data.get("qq", ""))
            if qq == str(self_id):
                mentions_self = True
            elif qq == "all":
                parts.append("@全体成员 ")
            else:
                parts.append(f"@{data.get('name') or qq} ")
        elif seg_type == "image":
            parts.append("[图片]")
        elif seg_type == "face":
            parts.append("[表情]")
        elif seg_type == "record":
            parts.append("[语音]")
        elif seg_type == "video":
            parts.append("[视频]")
        elif seg_type == "file":
            parts.append(f"[文件:{data.get('file') or data.get('name') or ''}]")
        elif seg_type in ("reply", "rps", "dice", "poke", "markdown"):
            # reply 是引用消息的 id；其余是 QQ 小玩意，不传给 Claude
            continue
        else:
            parts.append(f"[{seg_type}]")
    return "".join(parts), mentions_self


def _extract_text_from_string(message: str, self_id: int) -> tuple[str, bool]:
    """解析 CQ 码格式（NapCat 消息格式设为 string 时）。"""
    parts: list[str] = []
    mentions_self = False
    pos = 0
    for m in _CQ_RE.finditer(message):
        if m.start() > pos:
            parts.append(_cq_unescape(message[pos : m.start()]))
        cq_type = m.group(1)
        params: dict[str, str] = {}
        for pair in m.group(2).lstrip(",").split(","):
            if "=" in pair:
                k, v = pair.split("=", 1)
                params[k] = _cq_unescape(v)
        if cq_type == "at":
            qq = params.get("qq", "")
            if qq == str(self_id):
                mentions_self = True
            elif qq == "all":
                parts.append("@全体成员 ")
            else:
                parts.append(f"@{params.get('name') or qq} ")
        elif cq_type == "image":
            parts.append("[图片]")
        elif cq_type == "face":
            parts.append("[表情]")
        elif cq_type == "record":
            parts.append("[语音]")
        elif cq_type == "video":
            parts.append("[视频]")
        elif cq_type == "file":
            parts.append(f"[文件:{params.get('file') or params.get('name') or ''}]")
        elif cq_type in ("reply", "rps", "dice", "poke", "markdown"):
            pass
        else:
            parts.append(f"[{cq_type}]")
        pos = m.end()
    if pos < len(message):
        parts.append(_cq_unescape(message[pos:]))
    return "".join(parts), mentions_self


def extract_message(event: dict) -> IncomingMessage | None:
    """从 OneBot 11 事件里提取一条用户消息；不相关的返回 None。"""
    if not isinstance(event, dict):
        return None
    # 只处理消息事件；meta_event / notice / request / message_sent 一律忽略
    if event.get("post_type") != "message":
        return None
    if event.get("sub_type") == "message_sent":
        return None
    message_type = event.get("message_type")
    if message_type not in ("private", "group"):
        return None
    try:
        self_id = int(event.get("self_id") or 0)
        user_id = int(event.get("user_id"))
    except (TypeError, ValueError):
        return None
    if self_id and user_id == self_id:
        return None

    sender = event.get("sender") or {}
    message = event.get("message")
    if isinstance(message, list):
        text, mentions_self = _extract_text_from_array(message, self_id)
    elif isinstance(message, str):
        text, mentions_self = _extract_text_from_string(message, self_id)
    else:
        message = event.get("raw_message")
        if not isinstance(message, str):
            return None
        text, mentions_self = _extract_text_from_string(message, self_id)

    text = text.strip()
    if not text and not (mentions_self and message_type == "group"):
        return None

    group_id = None
    if message_type == "group":
        try:
            group_id = int(event.get("group_id"))
        except (TypeError, ValueError):
            return None

    try:
        message_id = int(event["message_id"]) if event.get("message_id") is not None else None
    except (TypeError, ValueError):
        message_id = None

    return IncomingMessage(
        kind=message_type,
        user_id=user_id,
        group_id=group_id,
        self_id=self_id,
        nickname=str(sender.get("nickname") or ""),
        card=str(sender.get("card") or ""),
        text=text,
        mentions_self=mentions_self,
        message_id=message_id,
    )


def split_text(text: str, limit: int = 1500) -> list[str]:
    """把长回复按长度分段，尽量在换行处切。"""
    text = text.strip()
    if not text:
        return []
    if limit <= 0 or len(text) <= limit:
        return [text]
    chunks: list[str] = []
    remaining = text
    while len(remaining) > limit:
        cut = remaining.rfind("\n", 0, limit + 1)
        if cut <= 0:
            cut = limit
        chunk = remaining[:cut].rstrip("\n")
        if chunk.strip():
            chunks.append(chunk)
        remaining = remaining[cut:].lstrip("\n")
    if remaining.strip():
        chunks.append(remaining.strip())
    return chunks


def build_prompt(msg: IncomingMessage, text: str) -> str:
    if msg.kind == "private":
        header = f"[QQ私聊] 发送者：{msg.sender_name}（QQ {msg.user_id}）"
    else:
        header = f"[QQ群聊] 群号：{msg.group_id}，发送者：{msg.sender_name}（QQ {msg.user_id}）"
    return f"{header}\n{text}"


# --------------------------------------------------------------------------- #
# 会话存储：每个 QQ 私聊 / 群 一个 Claude Code 会话
# --------------------------------------------------------------------------- #


class SessionStore:
    def __init__(self, path: Path):
        self.path = path
        self._lock = threading.Lock()
        self._data: dict[str, dict] = {}
        try:
            loaded = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                self._data = loaded
        except FileNotFoundError:
            pass
        except Exception as exc:  # 文件损坏时不阻塞启动
            log.warning("读取会话文件 %s 失败，将忽略旧会话：%s", path, exc)

    def get(self, key: str) -> str | None:
        with self._lock:
            entry = self._data.get(key)
            if isinstance(entry, dict):
                sid = entry.get("session_id")
                return str(sid) if sid else None
            return None

    def set(self, key: str, session_id: str) -> None:
        with self._lock:
            self._data[key] = {
                "session_id": session_id,
                "updated": time.strftime("%Y-%m-%d %H:%M:%S"),
            }
            self._save_locked()

    def reset(self, key: str) -> None:
        with self._lock:
            if self._data.pop(key, None) is not None:
                self._save_locked()

    def _save_locked(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_name(self.path.name + ".tmp")
            tmp.write_text(json.dumps(self._data, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(tmp, self.path)
        except Exception as exc:
            log.warning("保存会话文件 %s 失败：%s", self.path, exc)


# --------------------------------------------------------------------------- #
# Claude Code 调用
# --------------------------------------------------------------------------- #


@dataclass
class ClaudeResult:
    ok: bool
    text: str
    session_id: str | None = None
    resume_failed: bool = False


def _parse_claude_json(stdout: str) -> dict | None:
    stdout = (stdout or "").strip()
    if not stdout:
        return None
    try:
        data = json.loads(stdout)
        return data if isinstance(data, dict) else None
    except json.JSONDecodeError:
        pass
    # 兼容 stdout 前面混入警告/日志的情况：从后往前找一行能解析的 JSON
    for line in reversed(stdout.splitlines()):
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            data = json.loads(line)
            if isinstance(data, dict):
                return data
        except json.JSONDecodeError:
            continue
    return None


class ClaudeRunner:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        self._env = os.environ.copy()
        for key in NESTED_SESSION_ENV_VARS:
            self._env.pop(key, None)

    def _build_cmd(self, resume_sid: str | None) -> list[str]:
        c = self.cfg
        cmd = [*c.claude_bin, "-p", "--output-format", "json", "--permission-prompts", "none"]
        if resume_sid:
            cmd += ["--resume", resume_sid]
        if c.claude_model:
            cmd += ["--model", c.claude_model]
        if c.claude_permission_mode:
            cmd += ["--permission-mode", c.claude_permission_mode]
        if c.claude_allowed_tools:
            cmd += ["--allowedTools", ",".join(c.claude_allowed_tools)]
        if c.claude_disallowed_tools:
            cmd += ["--disallowedTools", ",".join(c.claude_disallowed_tools)]
        if c.claude_append_system_prompt:
            cmd += ["--append-system-prompt", c.claude_append_system_prompt]
        if c.claude_max_turns > 0:
            cmd += ["--max-turns", str(c.claude_max_turns)]
        cmd += c.claude_extra_args
        return cmd

    def run(self, prompt: str, session_id: str | None) -> ClaudeResult:
        if session_id:
            result = self._invoke(prompt, session_id)
            if result.ok or not result.resume_failed:
                return result
            log.warning("会话 %s 无法恢复，改用新会话重试", session_id)
            retry = self._invoke(prompt, None)
            if not retry.ok:
                retry.resume_failed = True
            return retry
        return self._invoke(prompt, None)

    def _invoke(self, prompt: str, resume_sid: str | None) -> ClaudeResult:
        cmd = self._build_cmd(resume_sid)
        c = self.cfg
        log.info(
            "调用 Claude Code（%s，prompt %d 字，cwd=%s）",
            f"续接会话 {resume_sid[:8]}…" if resume_sid else "新会话",
            len(prompt),
            c.claude_cwd,
        )
        if not Path(c.claude_cwd).is_dir():
            return ClaudeResult(False, f"[claude] cwd 工作目录不存在：{c.claude_cwd}")
        t0 = time.monotonic()
        kwargs: dict = {}
        if sys.platform == "win32":
            kwargs["creationflags"] = subprocess.CREATE_NO_WINDOW
        try:
            proc = subprocess.run(
                cmd,
                input=prompt,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                cwd=c.claude_cwd,
                env=self._env,
                timeout=c.claude_timeout_seconds,
                **kwargs,
            )
        except FileNotFoundError:
            return ClaudeResult(
                False,
                f"找不到 Claude Code 可执行文件：{cmd[0]}。请检查 config.toml 的 [claude] bin（claude 是否在 PATH 里，或填完整路径）。",
            )
        except subprocess.TimeoutExpired:
            return ClaudeResult(
                False, f"Claude Code 处理超时（超过 {c.claude_timeout_seconds} 秒），已终止。"
            )
        except OSError as exc:
            return ClaudeResult(False, f"无法启动 Claude Code：{exc}")

        elapsed = time.monotonic() - t0
        data = _parse_claude_json(proc.stdout)

        if proc.returncode == 0 and isinstance(data, dict) and not data.get("is_error"):
            sid = data.get("session_id") or resume_sid
            text = data.get("result")
            if not isinstance(text, str) or not text.strip():
                text = "（Claude 没有返回文字内容）"
            cost = data.get("total_cost_usd")
            log.info(
                "Claude 回复完成：%d 字，用时 %.1fs，费用 $%s，会话 %s",
                len(text),
                elapsed,
                cost if cost is not None else "?",
                (sid or "?")[:8],
            )
            return ClaudeResult(True, text.strip(), str(sid) if sid else None)

        # 失败：尽量从 JSON 或 stderr 里拿原因
        err_text = ""
        if isinstance(data, dict):
            err_text = str(data.get("result") or data.get("error") or "").strip()
        if not err_text:
            err_text = (proc.stderr or "").strip() or (proc.stdout or "").strip()
        err_text = err_text[:1000] or f"exit code {proc.returncode}"
        lowered = err_text.lower()
        resume_failed = bool(resume_sid) and proc.returncode != 0 and (
            "no conversation found" in lowered or "session id" in lowered
        )
        log.warning("Claude Code 调用失败（rc=%s，用时 %.1fs）：%s", proc.returncode, elapsed, err_text[:300])
        return ClaudeResult(False, err_text, None, resume_failed=resume_failed)


# --------------------------------------------------------------------------- #
# 发送消息：HTTP API / WebSocket 两种方式
# --------------------------------------------------------------------------- #


def _action_for(kind: str, target_id: int, text: str) -> tuple[str, dict]:
    if kind == "private":
        return "send_private_msg", {"user_id": target_id, "message": text}
    return "send_group_msg", {"group_id": target_id, "message": text}


class HttpMessenger:
    """调用 NapCat 的 HTTP 服务器（OneBot 11 HTTP API）回复消息。"""

    def __init__(self, api_url: str, token: str = ""):
        self.api_url = api_url.rstrip("/")
        self.token = token

    def _call(self, action: str, payload: dict) -> bool:
        url = f"{self.api_url}/{action}"
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {"Content-Type": "application/json; charset=utf-8"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                raw = resp.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode("utf-8", "replace")[:300]
            log.error("NapCat API %s 返回 HTTP %s：%s", action, exc.code, detail)
            return False
        except Exception as exc:
            log.error("调用 NapCat API %s 失败：%s（检查 [napcat] api_url 和 NapCat HTTP 服务器是否开启）", action, exc)
            return False
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            log.warning("NapCat API %s 返回非 JSON：%s", action, raw[:200])
            return False
        if not isinstance(data, dict) or (
            str(data.get("status", "")).lower() not in ("ok", "async")
            and data.get("retcode") not in (0, 1)
        ):
            log.error("NapCat API %s 返回失败：%s", action, raw[:300])
            return False
        return True

    def send_text(self, kind: str, target_id: int, text: str) -> bool:
        action, payload = _action_for(kind, target_id, text)
        return self._call(action, payload)


class WsMessenger:
    """连接 NapCat 的 WebSocket 服务器：收事件和发 API 调用走同一条连接。"""

    def __init__(self, url: str, token: str, on_event):
        self.url = url
        self.token = token
        self.on_event = on_event
        self.loop: asyncio.AbstractEventLoop | None = None
        self._ws = None
        self._pending: dict[str, asyncio.Future] = {}
        self._connected = threading.Event()

    def send_text(self, kind: str, target_id: int, text: str) -> bool:
        if self.loop is None or not self._connected.is_set():
            log.error("NapCat WebSocket 未连接，无法发送消息")
            return False
        action, payload = _action_for(kind, target_id, text)
        try:
            future = asyncio.run_coroutine_threadsafe(self._call(action, payload), self.loop)
            return future.result(timeout=35)
        except Exception as exc:
            log.error("WS 调用 %s 失败：%s", action, exc)
            return False

    async def _call(self, action: str, params: dict) -> bool:
        ws = self._ws
        if ws is None:
            log.error("NapCat WebSocket 未连接，无法调用 %s", action)
            return False
        echo = uuid.uuid4().hex
        fut: asyncio.Future = self.loop.create_future()
        self._pending[echo] = fut
        try:
            await ws.send(json.dumps({"action": action, "params": params, "echo": echo}, ensure_ascii=False))
            resp = await asyncio.wait_for(fut, timeout=30)
        except Exception as exc:
            log.error("WS 调用 %s 失败：%s", action, exc)
            return False
        finally:
            self._pending.pop(echo, None)
        ok = isinstance(resp, dict) and (
            str(resp.get("status", "")).lower() in ("ok", "async") or resp.get("retcode") in (0, 1)
        )
        if not ok:
            log.error("WS 调用 %s 返回失败：%s", action, str(resp)[:300])
        return ok

    def _on_raw(self, raw) -> None:
        try:
            if isinstance(raw, bytes):
                raw = raw.decode("utf-8", "replace")
            obj = json.loads(raw)
        except Exception:
            log.debug("无法解析 WS 消息：%s", str(raw)[:200])
            return
        if not isinstance(obj, dict):
            return
        if "echo" in obj and "post_type" not in obj:
            fut = self._pending.get(str(obj.get("echo")))
            if fut is not None and not fut.done():
                fut.set_result(obj)
            return
        if "post_type" in obj:
            try:
                self.on_event(obj)
            except Exception:
                log.exception("处理 WS 事件失败")

    async def _run(self) -> None:
        import websockets

        headers = {"Authorization": f"Bearer {self.token}"} if self.token else None
        backoff = 1.0
        while True:
            try:
                async with websockets.connect(
                    self.url,
                    additional_headers=headers,
                    proxy=None,  # 直连，避免系统 HTTP_PROXY 环境变量把 WS 流量带去代理
                    max_size=16 * 1024 * 1024,
                ) as ws:
                    self._ws = ws
                    self._connected.set()
                    backoff = 1.0
                    log.info("已连接 NapCat WebSocket：%s", self.url)
                    async for raw in ws:
                        self._on_raw(raw)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.warning("NapCat WebSocket 连接断开/失败：%s", exc)
            finally:
                self._connected.clear()
                self._ws = None
                for fut in self._pending.values():
                    if not fut.done():
                        fut.set_exception(ConnectionError("WebSocket 已断开"))
                self._pending.clear()
            log.info("%.0f 秒后重连 NapCat WebSocket…", backoff)
            await asyncio.sleep(backoff)
            backoff = min(backoff * 2, 30.0)

    def run_forever(self) -> None:
        self.loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self.loop)
        try:
            self.loop.run_until_complete(self._run())
        except KeyboardInterrupt:
            log.info("收到 Ctrl+C，退出")


# --------------------------------------------------------------------------- #
# 消息调度：访问控制、命令、按会话排队、调用 Claude、回复
# --------------------------------------------------------------------------- #


class Dispatcher:
    def __init__(self, cfg: Config, runner: ClaudeRunner, messenger, sessions: SessionStore):
        self.cfg = cfg
        self.runner = runner
        self.messenger = messenger
        self.sessions = sessions
        self._lock = threading.Lock()
        self._queues: dict[str, queue.Queue] = {}
        self._workers: dict[str, threading.Thread] = {}
        self._logged_groups: set[int] = set()

    # ---- 入口（来自 HTTP 服务线程 / WS 事件循环线程）----

    def submit(self, event: dict) -> None:
        try:
            msg = extract_message(event)
        except Exception:
            log.exception("解析 OneBot 事件失败")
            return
        if msg is None:
            return
        text = self._admit(msg)
        if text is None:
            return
        key = msg.conv_key
        with self._lock:
            q = self._queues.get(key)
            if q is None:
                q = queue.Queue()
                self._queues[key] = q
                worker = threading.Thread(
                    target=self._worker, args=(key, q), name=f"worker-{key}", daemon=True
                )
                self._workers[key] = worker
                worker.start()
        log.info("收到 %s 的消息：%s", key, _preview(text))
        q.put((msg, text))

    def _admit(self, msg: IncomingMessage) -> str | None:
        """访问控制 + 去掉触发前缀。允许处理返回清理后的文本，否则 None。"""
        cfg = self.cfg
        text = msg.text.strip()

        if msg.kind == "private":
            if msg.user_id not in cfg.allowed_users:
                log.info(
                    "忽略私聊 user_id=%s：不在 allowed_users 白名单中。"
                    "如需允许，把这个 QQ 号加入 config.toml 的 [access] allowed_users 并重启。",
                    msg.user_id,
                )
                return None
            if cfg.trigger_prefix:
                if not text.startswith(cfg.trigger_prefix):
                    return None
                text = text[len(cfg.trigger_prefix) :].strip()
        else:
            group_id = int(msg.group_id or 0)
            if group_id not in cfg.allowed_groups:
                if group_id not in self._logged_groups:
                    self._logged_groups.add(group_id)
                    log.info(
                        "忽略群 %s 的消息：不在 allowed_groups 白名单中。"
                        "如需允许，把群号加入 config.toml 的 [access] allowed_groups 并重启。",
                        group_id,
                    )
                return None
            prefix = cfg.trigger_prefix
            matched_prefix = bool(prefix) and text.startswith(prefix)
            if cfg.group_require_at and not msg.mentions_self and not matched_prefix:
                log.debug("忽略群 %s 中未 @机器人 的消息", group_id)
                return None
            if matched_prefix:
                text = text[len(prefix) :].strip()

        if not text:
            if msg.mentions_self:
                return "（用户 @ 了你，但没有附带文字）"
            return None
        return text

    # ---- 每个会话一个工作线程，按顺序处理，避免同一会话并发写历史 ----

    def _worker(self, key: str, q: queue.Queue) -> None:
        while True:
            msg, text = q.get()
            try:
                self._handle(key, msg, text)
            except Exception:
                log.exception("处理消息时出现未预期错误")
                try:
                    self._reply(msg, "处理消息时出错了，请稍后再试。")
                except Exception:
                    pass
            finally:
                q.task_done()

    def _handle(self, key: str, msg: IncomingMessage, text: str) -> None:
        command = COMMAND_ALIASES.get(text.strip().lower())
        if command == "reset":
            self.sessions.reset(key)
            log.info("已重置会话 %s", key)
            self._reply(msg, "已清除上下文，开始新会话。")
            return
        if command == "help":
            self._reply(msg, HELP_TEXT)
            return
        if command == "ping":
            self._reply(msg, "pong")
            return
        if command == "id":
            if msg.kind == "private":
                self._reply(msg, f"你的 QQ 号：{msg.user_id}\n当前会话标识：{key}")
            else:
                self._reply(
                    msg, f"群号：{msg.group_id}\n你的 QQ 号：{msg.user_id}\n当前群会话标识：{key}"
                )
            return

        session_id = self.sessions.get(key)
        done = threading.Event()
        self._start_working_notice(msg, done)
        try:
            result = self.runner.run(build_prompt(msg, text), session_id)
        finally:
            done.set()

        if result.ok:
            if result.session_id and result.session_id != session_id:
                self.sessions.set(key, result.session_id)
            self._reply(msg, result.text)
        else:
            if result.resume_failed:
                self.sessions.reset(key)
            self._reply(msg, f"处理失败：{result.text[:800]}")

    def _start_working_notice(self, msg: IncomingMessage, done: threading.Event) -> None:
        delay = self.cfg.working_notice_after_seconds
        if delay <= 0:
            return

        def fire() -> None:
            if not done.is_set():
                self._reply(msg, "还在处理中，请稍候…")

        timer = threading.Timer(delay, fire)
        timer.daemon = True
        timer.start()

    def _reply(self, msg: IncomingMessage, text: str) -> None:
        chunks = split_text(text, self.cfg.max_chunk_chars)
        if not chunks:
            return
        for i, chunk in enumerate(chunks):
            ok = self.messenger.send_text(msg.kind, msg.reply_target, chunk)
            if not ok:
                log.error("发送回复失败（%s，第 %d/%d 段）", msg.conv_key, i + 1, len(chunks))
                return
            if i < len(chunks) - 1:
                time.sleep(0.15)
        log.info("已回复 %s（%d 段，共 %d 字）", msg.conv_key, len(chunks), sum(len(c) for c in chunks))


def _preview(text: str, limit: int = 80) -> str:
    one_line = " ".join(text.split())
    return one_line if len(one_line) <= limit else one_line[:limit] + "…"


# --------------------------------------------------------------------------- #
# HTTP 上报服务（NapCat「HTTP客户端」POST 事件到这里）
# --------------------------------------------------------------------------- #


class WebhookServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, cfg: Config, dispatcher: Dispatcher):
        self.cfg = cfg
        self.dispatcher = dispatcher
        super().__init__(addr, WebhookHandler)


class WebhookHandler(BaseHTTPRequestHandler):
    server_version = "cc-napcat"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:  # 把默认 stderr 访问日志降级
        log.debug("HTTP %s - " + fmt, self.address_string(), *args)

    def _send_json(self, code: int, obj: dict) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _token_ok(self, query: dict) -> bool:
        expected = self.server.cfg.webhook_token
        if not expected:
            return True
        auth = self.headers.get("Authorization", "")
        if auth.startswith("Bearer ") and hmac.compare_digest(auth[7:].strip(), expected):
            return True
        token = (query.get("access_token") or [""])[0]
        return hmac.compare_digest(token, expected)

    def do_GET(self) -> None:
        path = urlsplit(self.path).path
        if path.rstrip("/") == "/health":
            self._send_json(200, {"status": "ok", "mode": "http"})
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self) -> None:
        parsed = urlsplit(self.path)
        expected_path = self.server.cfg.http_path.rstrip("/") or "/"
        actual_path = parsed.path.rstrip("/") or "/"
        if actual_path != expected_path:
            self._send_json(404, {"error": "not found"})
            return
        query = parse_qs(parsed.query)
        if not self._token_ok(query):
            log.warning("收到 token 不匹配的 webhook 请求，已拒绝（来自 %s）", self.address_string())
            self._send_json(401, {"error": "unauthorized"})
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length <= 0:
            self._send_json(400, {"error": "empty body"})
            return
        if length > 8 * 1024 * 1024:
            self._send_json(413, {"error": "body too large"})
            return
        try:
            event = json.loads(self.rfile.read(length).decode("utf-8", "replace"))
        except Exception:
            self._send_json(400, {"error": "invalid json"})
            return
        if not isinstance(event, dict):
            self._send_json(400, {"error": "invalid event"})
            return
        try:
            # submit 只做解析和入队，很快返回；Claude 在后台线程里跑
            self.server.dispatcher.submit(event)
        except Exception:
            log.exception("处理 webhook 事件失败")
        self._send_json(200, {"status": "ok"})


# --------------------------------------------------------------------------- #
# 日志与入口
# --------------------------------------------------------------------------- #


def setup_logging(cfg: Config) -> None:
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    formatter = logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s", "%Y-%m-%d %H:%M:%S")

    console = logging.StreamHandler()
    console.setFormatter(formatter)
    root.addHandler(console)
    try:
        sys.stderr.reconfigure(errors="backslashreplace")
    except Exception:
        pass

    if cfg.log_file:
        try:
            Path(cfg.log_file).parent.mkdir(parents=True, exist_ok=True)
            file_handler = RotatingFileHandler(
                cfg.log_file, maxBytes=5 * 1024 * 1024, backupCount=3, encoding="utf-8"
            )
            file_handler.setFormatter(formatter)
            root.addHandler(file_handler)
        except Exception as exc:
            log.warning("无法写入日志文件 %s：%s", cfg.log_file, exc)

    # websockets 库自己的日志太吵
    logging.getLogger("websockets").setLevel(logging.WARNING)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="NapCat (OneBot 11) <-> Claude Code 桥接程序")
    parser.add_argument("--config", default=str(BASE_DIR / "config.toml"), help="配置文件路径（默认：同目录 config.toml）")
    args = parser.parse_args(argv)

    try:
        cfg = load_config(Path(args.config))
    except ConfigError as exc:
        print(f"配置错误：{exc}", file=sys.stderr)
        return 2

    setup_logging(cfg)
    log.info("cc-napcat 启动：mode=%s，Claude 工作目录=%s", cfg.mode, cfg.claude_cwd)
    if not Path(cfg.claude_cwd).is_dir():
        log.warning("[claude] cwd 目录不存在：%s（Claude Code 可能会启动失败）", cfg.claude_cwd)
    if not cfg.allowed_users:
        log.warning("allowed_users 为空：所有私聊都会被忽略。先用 QQ 给机器人发一条消息，从日志里复制 user_id 填入 config.toml。")
    if not cfg.allowed_groups:
        log.info("allowed_groups 为空：所有群消息都会被忽略（只做私聊可以不管）。")

    sessions = SessionStore(Path(cfg.sessions_file))
    runner = ClaudeRunner(cfg)

    if cfg.mode == "http":
        messenger = HttpMessenger(cfg.napcat_api_url, cfg.napcat_token)
        dispatcher = Dispatcher(cfg, runner, messenger, sessions)
        try:
            server = WebhookServer((cfg.http_listen_host, cfg.http_listen_port), cfg, dispatcher)
        except OSError as exc:
            log.error("无法监听 %s:%d：%s（端口被占用？改 config.toml 的 http_listen_port）", cfg.http_listen_host, cfg.http_listen_port, exc)
            return 1
        log.info(
            "HTTP 上报服务已监听 http://%s:%d%s（NapCat「HTTP客户端」的 URL 填这个），回复 API：%s",
            cfg.http_listen_host,
            cfg.http_listen_port,
            cfg.http_path,
            cfg.napcat_api_url,
        )
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            log.info("收到 Ctrl+C，退出")
        finally:
            server.server_close()
        return 0

    # mode == "ws"
    holder: dict[str, Dispatcher] = {}

    def on_event(ev: dict) -> None:
        holder["dispatcher"].submit(ev)

    ws = WsMessenger(cfg.ws_url, cfg.ws_token, on_event)
    holder["dispatcher"] = Dispatcher(cfg, runner, ws, sessions)
    ws.run_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())

from __future__ import annotations

import json
import logging
import os
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path

from .config import Config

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

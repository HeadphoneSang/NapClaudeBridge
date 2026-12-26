from __future__ import annotations

import logging
import threading

from .claude import ClaudeRunner
from .onebot import IncomingMessage
from .replies import ReplyService
from .sessions import SessionStore

log = logging.getLogger("bridge")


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


def build_prompt(msg: IncomingMessage, text: str) -> str:
    if msg.kind == "private":
        header = f"[QQ私聊] 发送者：{msg.sender_name}（QQ {msg.user_id}）"
    else:
        header = f"[QQ群聊] 群号：{msg.group_id}，发送者：{msg.sender_name}（QQ {msg.user_id}）"
    return f"{header}\n{text}"


class ConversationService:
    def __init__(self, runner: ClaudeRunner, sessions: SessionStore, replies: ReplyService):
        self.runner = runner
        self.sessions = sessions
        self.replies = replies

    def handle(self, key: str, msg: IncomingMessage, text: str) -> None:
        command = COMMAND_ALIASES.get(text.strip().lower())
        if command == "reset":
            self.sessions.reset(key)
            log.info("已重置会话 %s", key)
            self.replies.reply(msg, "已清除上下文，开始新会话。")
            return
        if command == "help":
            self.replies.reply(msg, HELP_TEXT)
            return
        if command == "ping":
            self.replies.reply(msg, "pong")
            return
        if command == "id":
            if msg.kind == "private":
                self.replies.reply(msg, f"你的 QQ 号：{msg.user_id}\n当前会话标识：{key}")
            else:
                self.replies.reply(
                    msg, f"群号：{msg.group_id}\n你的 QQ 号：{msg.user_id}\n当前群会话标识：{key}"
                )
            return

        session_id = self.sessions.get(key)
        done = threading.Event()
        self.replies.start_working_notice(msg, done)
        try:
            result = self.runner.run(build_prompt(msg, text), session_id)
        finally:
            done.set()

        if result.ok:
            if result.session_id and result.session_id != session_id:
                self.sessions.set(key, result.session_id)
            self.replies.reply(msg, result.text)
        else:
            if result.resume_failed:
                self.sessions.reset(key)
            self.replies.reply(msg, f"处理失败：{result.text[:800]}")

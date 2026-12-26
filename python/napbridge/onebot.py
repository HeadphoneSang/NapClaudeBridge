from __future__ import annotations

import re
from dataclasses import dataclass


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

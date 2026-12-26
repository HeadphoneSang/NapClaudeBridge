from __future__ import annotations

import logging

from .config import Config
from .onebot import IncomingMessage

log = logging.getLogger("bridge")


class AccessPolicy:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        self._logged_groups: set[int] = set()

    def admit(self, msg: IncomingMessage) -> str | None:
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

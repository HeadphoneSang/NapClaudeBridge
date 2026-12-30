package cc.napcat.bridge.core;

import cc.napcat.bridge.config.Config;
import cc.napcat.bridge.model.IncomingMessage;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

final class AccessPolicy {
    private static final Logger LOG = Logger.getLogger("bridge");
    private final Config cfg;
    private final Set<Long> loggedGroups = ConcurrentHashMap.newKeySet();

    AccessPolicy(Config cfg) {
        this.cfg = cfg;
    }

    /** 访问控制 + 去掉触发前缀。允许处理返回清理后的文本，否则 null。 */
    String admit(IncomingMessage msg) {
        String text = msg.text().strip();

        if (msg.kind().equals("private")) {
            if (!cfg.allowedUsers.contains(msg.userId())) {
                LOG.info("忽略私聊 user_id=" + msg.userId() + "：不在 allowed_users 白名单中。"
                        + "如需允许，把这个 QQ 号加入 config.properties 的 access.allowed.users 并重启。");
                return null;
            }
            if (!cfg.triggerPrefix.isEmpty()) {
                if (!text.startsWith(cfg.triggerPrefix)) {
                    return null;
                }
                text = text.substring(cfg.triggerPrefix.length()).strip();
            }
        } else {
            long groupId = msg.groupId() == null ? 0L : msg.groupId();
            if (!cfg.allowedGroups.contains(groupId)) {
                if (loggedGroups.add(groupId)) {
                    LOG.info("忽略群 " + groupId + " 的消息：不在 allowed_groups 白名单中。"
                            + "如需允许，把群号加入 config.properties 的 access.allowed.groups 并重启。");
                }
                return null;
            }
            String prefix = cfg.triggerPrefix;
            boolean matchedPrefix = !prefix.isEmpty() && text.startsWith(prefix);
            if (cfg.groupRequireAt && !msg.mentionsSelf() && !matchedPrefix) {
                LOG.fine("忽略群 " + groupId + " 中未 @机器人 的消息");
                return null;
            }
            if (matchedPrefix) {
                text = text.substring(prefix.length()).strip();
            }
        }

        if (text.isEmpty()) {
            if (msg.mentionsSelf()) {
                return "（用户 @ 了你，但没有附带文字）";
            }
            return null;
        }
        return text;
    }
}

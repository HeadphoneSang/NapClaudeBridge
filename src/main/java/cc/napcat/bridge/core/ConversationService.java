package cc.napcat.bridge.core;

import cc.napcat.bridge.claude.ChatClient;
import cc.napcat.bridge.model.IncomingMessage;
import cc.napcat.bridge.util.TextUtils;

import java.util.logging.Logger;

public final class ConversationService {
    private static final Logger LOG = Logger.getLogger("bridge");
    private final ChatClient client;
    private final SessionStore sessions;
    private final ReplyService replies;

    public ConversationService(ChatClient client, SessionStore sessions, ReplyService replies) {
        this.client = client;
        this.sessions = sessions;
        this.replies = replies;
    }

    public void handle(IncomingMessage msg, String text) {
        try {
            String commandReply = Commands.execute(msg, text, sessions);
            replies.reply(msg, commandReply != null ? commandReply : chat(msg, text));
        } catch (RuntimeException e) {
            LOG.log(java.util.logging.Level.SEVERE, "处理消息失败 " + msg.convKey(), e);
            replies.reply(msg, "处理消息时出错了，请稍后再试。");
        }
    }

    private String chat(IncomingMessage msg, String text) {
        String key = msg.convKey();
        String sessionId = sessions.get(key);
        Runnable cancelNotice = replies.scheduleNotice(msg);
        ChatClient.Result result;
        try {
            result = client.run(buildPrompt(msg, text), sessionId);
        } finally {
            cancelNotice.run();
        }
        if (!result.ok()) {
            if (result.resumeFailed()) {
                sessions.reset(key);
            }
            return "处理失败：" + TextUtils.truncate(result.text(), 800);
        }
        if (result.sessionId() != null && !result.sessionId().equals(sessionId)) {
            sessions.set(key, result.sessionId());
        }
        return result.text();
    }

    public static String buildPrompt(IncomingMessage msg, String text) {
        String header;
        if (msg.kind().equals("private")) {
            header = "[QQ私聊] 发送者：" + msg.senderName() + "（QQ " + msg.userId() + "）";
        } else {
            header = "[QQ群聊] 群号：" + msg.groupId() + "，发送者：" + msg.senderName() + "（QQ " + msg.userId() + "）";
        }
        return header + "\n" + text;
    }
}

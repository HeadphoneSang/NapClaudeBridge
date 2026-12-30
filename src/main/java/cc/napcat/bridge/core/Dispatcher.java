package cc.napcat.bridge.core;

import cc.napcat.bridge.claude.ChatClient;
import cc.napcat.bridge.config.Config;
import cc.napcat.bridge.messenger.Messenger;
import cc.napcat.bridge.model.IncomingMessage;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 每个会话一个串行执行器，网络线程只解析、过滤和投递。 */
public final class Dispatcher {
    private static final Logger LOG = Logger.getLogger("bridge");
    private final AccessPolicy policy;
    private final ConversationService conversations;
    private final ConcurrentHashMap<String, Executor> workers = new ConcurrentHashMap<>();

    public Dispatcher(Config cfg, ChatClient client, Messenger messenger, SessionStore sessions) {
        policy = new AccessPolicy(cfg);
        conversations = new ConversationService(client, sessions, new ReplyService(cfg, messenger));
    }

    public void submit(JsonNode event) {
        IncomingMessage msg;
        try {
            msg = MessageParser.extractMessage(event);
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "解析 OneBot 事件失败", e);
            return;
        }
        if (msg == null) {
            return;
        }
        String text = policy.admit(msg);
        if (text == null) {
            return;
        }
        String key = msg.convKey();
        LOG.info("收到 " + key + " 的消息：" + preview(text));
        workers.computeIfAbsent(key, id -> Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("worker-" + id).factory()))
                .execute(() -> conversations.handle(msg, text));
    }

    private static String preview(String text, int limit) {
        String oneLine = text.replaceAll("\\s+", " ").strip();
        return oneLine.length() <= limit ? oneLine : oneLine.substring(0, limit) + "…";
    }

    private static String preview(String text) {
        return preview(text, 80);
    }
}

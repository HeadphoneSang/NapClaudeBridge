package cc.napcat.bridge;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 消息调度：访问控制 -> 按会话（private:QQ / group:群号）排队 -> 调用 Claude -> 回复。
 * 每个会话一个虚拟线程按顺序处理，不同会话互不阻塞。
 */
public final class Dispatcher {

    private static final Logger LOG = Logger.getLogger("bridge");

    private record Job(MessageParser.IncomingMessage msg, String text) {
    }

    private final Config cfg;
    private final ClaudeRunner runner;
    private final Messenger messenger;
    private final SessionStore sessions;
    private final Object lock = new Object();
    private final Map<String, BlockingQueue<Job>> queues = new ConcurrentHashMap<>();
    private final Set<Long> loggedGroups = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "working-notice");
        t.setDaemon(true);
        return t;
    });

    public Dispatcher(Config cfg, ClaudeRunner runner, Messenger messenger, SessionStore sessions) {
        this.cfg = cfg;
        this.runner = runner;
        this.messenger = messenger;
        this.sessions = sessions;
    }

    /** 入口：来自 HTTP 服务线程 / WS 事件线程。只做解析和入队，很快返回。 */
    public void submit(JsonNode event) {
        MessageParser.IncomingMessage msg;
        try {
            msg = MessageParser.extractMessage(event);
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "解析 OneBot 事件失败", e);
            return;
        }
        if (msg == null) {
            return;
        }
        String text = admit(msg);
        if (text == null) {
            return;
        }
        String key = msg.convKey();
        BlockingQueue<Job> q = queues.get(key);
        if (q == null) {
            synchronized (lock) {
                q = queues.get(key);
                if (q == null) {
                    q = new LinkedBlockingQueue<>();
                    queues.put(key, q);
                    final BlockingQueue<Job> fq = q;
                    Thread.ofVirtual().name("worker-" + key).start(() -> worker(key, fq));
                }
            }
        }
        LOG.info("收到 " + key + " 的消息：" + preview(text));
        q.add(new Job(msg, text));
    }

    /** 访问控制 + 去掉触发前缀。允许处理返回清理后的文本，否则 null。 */
    private String admit(MessageParser.IncomingMessage msg) {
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

    private void worker(String key, BlockingQueue<Job> q) {
        while (true) {
            Job job;
            try {
                job = q.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                handle(key, job.msg(), job.text());
            } catch (Throwable t) {
                LOG.log(Level.SEVERE, "处理消息时出现未预期错误", t);
                try {
                    reply(job.msg(), "处理消息时出错了，请稍后再试。");
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void handle(String key, MessageParser.IncomingMessage msg, String text) {
        String command = MessageParser.commandOf(text);
        if (command != null) {
            switch (command) {
                case "reset" -> {
                    sessions.reset(key);
                    LOG.info("已重置会话 " + key);
                    reply(msg, "已清除上下文，开始新会话。");
                    return;
                }
                case "help" -> {
                    reply(msg, MessageParser.HELP_TEXT);
                    return;
                }
                case "ping" -> {
                    reply(msg, "pong");
                    return;
                }
                case "id" -> {
                    if (msg.kind().equals("private")) {
                        reply(msg, "你的 QQ 号：" + msg.userId() + "\n当前会话标识：" + key);
                    } else {
                        reply(msg, "群号：" + msg.groupId() + "\n你的 QQ 号：" + msg.userId() + "\n当前群会话标识：" + key);
                    }
                    return;
                }
                default -> {
                }
            }
        }

        String sessionId = sessions.get(key);
        AtomicBoolean done = new AtomicBoolean(false);
        scheduleWorkingNotice(msg, done);
        ClaudeRunner.Result result;
        try {
            result = runner.run(MessageParser.buildPrompt(msg, text), sessionId);
        } finally {
            done.set(true);
        }

        if (result.ok()) {
            if (result.sessionId() != null && !result.sessionId().equals(sessionId)) {
                sessions.set(key, result.sessionId());
            }
            reply(msg, result.text());
        } else {
            if (result.resumeFailed()) {
                sessions.reset(key);
            }
            reply(msg, "处理失败：" + ClaudeRunner.truncate(result.text(), 800));
        }
    }

    private void scheduleWorkingNotice(MessageParser.IncomingMessage msg, AtomicBoolean done) {
        int delay = cfg.workingNoticeAfterSeconds;
        if (delay <= 0) {
            return;
        }
        timer.schedule(() -> {
            if (!done.get()) {
                reply(msg, "还在处理中，请稍候…");
            }
        }, delay, TimeUnit.SECONDS);
    }

    private void reply(MessageParser.IncomingMessage msg, String text) {
        List<String> chunks = MessageParser.splitText(text, cfg.maxChunkChars);
        if (chunks.isEmpty()) {
            return;
        }
        long total = 0;
        for (int i = 0; i < chunks.size(); i++) {
            String chunk = chunks.get(i);
            boolean ok = messenger.sendText(msg.kind(), msg.replyTarget(), chunk);
            if (!ok) {
                LOG.severe("发送回复失败（" + msg.convKey() + "，第 " + (i + 1) + "/" + chunks.size() + " 段）");
                return;
            }
            total += chunk.length();
            if (i < chunks.size() - 1) {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        LOG.info("已回复 " + msg.convKey() + "（" + chunks.size() + " 段，共 " + total + " 字）");
    }

    private static String preview(String text, int limit) {
        String oneLine = text.replaceAll("\\s+", " ").strip();
        return oneLine.length() <= limit ? oneLine : oneLine.substring(0, limit) + "…";
    }

    private static String preview(String text) {
        return preview(text, 80);
    }
}

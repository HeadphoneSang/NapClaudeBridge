package cc.napcat.bridge.core;

import cc.napcat.bridge.config.Config;
import cc.napcat.bridge.messenger.Messenger;
import cc.napcat.bridge.model.IncomingMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public final class ReplyService {
    private static final Logger LOG = Logger.getLogger("bridge");
    private final Config cfg;
    private final Messenger messenger;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "working-notice");
        t.setDaemon(true);
        return t;
    });

    public ReplyService(Config cfg, Messenger messenger) {
        this.cfg = cfg;
        this.messenger = messenger;
    }

    Runnable scheduleNotice(IncomingMessage msg) {
        if (cfg.workingNoticeAfterSeconds <= 0) {
            return () -> {};
        }
        var notice = timer.schedule(() -> reply(msg, "还在处理中，请稍候…"),
                cfg.workingNoticeAfterSeconds, TimeUnit.SECONDS);
        return () -> notice.cancel(false);
    }

    void reply(IncomingMessage msg, String text) {
        List<String> chunks = splitText(text, cfg.maxChunkChars);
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

    /** 把长回复按长度分段，尽量在换行处切。 */
    public static List<String> splitText(String text, int limit) {
        List<String> chunks = new ArrayList<>();
        if (text == null) {
            return chunks;
        }
        String remaining = text.strip();
        if (remaining.isEmpty()) {
            return chunks;
        }
        if (limit <= 0 || remaining.length() <= limit) {
            chunks.add(remaining);
            return chunks;
        }
        while (remaining.length() > limit) {
            int cut = remaining.lastIndexOf('\n', limit);
            if (cut <= 0) {
                cut = limit;
            }
            String chunk = stripTrailingNewlines(remaining.substring(0, cut));
            if (!chunk.isBlank()) {
                chunks.add(chunk);
            }
            remaining = stripLeadingNewlines(remaining.substring(cut));
        }
        if (!remaining.isBlank()) {
            chunks.add(remaining.strip());
        }
        return chunks;
    }

    private static String stripLeadingNewlines(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == '\n') {
            i++;
        }
        return s.substring(i);
    }

    private static String stripTrailingNewlines(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '\n') {
            end--;
        }
        return s.substring(0, end);
    }
}

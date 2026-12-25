package cc.napcat.bridge;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OneBot 11 事件解析、触发词/命令解析、长文本分段、prompt 组装。
 */
public final class MessageParser {

    private MessageParser() {
    }

    public static final String HELP_TEXT =
            "可用命令（整条消息只发命令本身）：\n"
                    + "/reset 或 /重置 —— 清空当前会话上下文，重新开始\n"
                    + "/help 或 /帮助 —— 显示本帮助\n"
                    + "/ping —— 检查机器人是否在线\n"
                    + "/id —— 查看自己的 QQ 号和当前会话标识\n"
                    + "其他消息会交给 Claude Code 处理。";

    public static final Map<String, String> COMMAND_ALIASES = Map.ofEntries(
            Map.entry("/reset", "reset"),
            Map.entry("/new", "reset"),
            Map.entry("/重置", "reset"),
            Map.entry("/新会话", "reset"),
            Map.entry("/清空上下文", "reset"),
            Map.entry("/help", "help"),
            Map.entry("/帮助", "help"),
            Map.entry("/ping", "ping"),
            Map.entry("/id", "id")
    );

    public record IncomingMessage(
            String kind,        // "private" | "group"
            long userId,
            Long groupId,
            long selfId,
            String nickname,
            String card,
            String text,
            boolean mentionsSelf,
            Long messageId
    ) {
        public String convKey() {
            return kind.equals("private") ? "private:" + userId : "group:" + groupId;
        }

        public String senderName() {
            if (card != null && !card.isEmpty()) {
                return card;
            }
            if (nickname != null && !nickname.isEmpty()) {
                return nickname;
            }
            return Long.toString(userId);
        }

        public long replyTarget() {
            return kind.equals("private") ? userId : (groupId == null ? 0L : groupId);
        }
    }

    private record Extraction(String text, boolean mentionsSelf) {
    }

    private static final Pattern CQ_RE = Pattern.compile("\\[CQ:([a-zA-Z_]+)((?:,[^\\]]*)?)\\]");

    /** 从 OneBot 11 事件里提取一条用户消息；不相关的返回 null。 */
    public static IncomingMessage extractMessage(JsonNode event) {
        if (event == null || !event.isObject()) {
            return null;
        }
        // 只处理消息事件；meta_event / notice / request / message_sent 一律忽略
        if (!"message".equals(event.path("post_type").asText(""))) {
            return null;
        }
        if ("message_sent".equals(event.path("sub_type").asText(""))) {
            return null;
        }
        String messageType = event.path("message_type").asText("");
        if (!messageType.equals("private") && !messageType.equals("group")) {
            return null;
        }
        JsonNode uidNode = event.get("user_id");
        if (uidNode == null || !uidNode.canConvertToLong()) {
            return null;
        }
        long userId = uidNode.asLong();
        long selfId = 0;
        JsonNode selfNode = event.get("self_id");
        if (selfNode != null && selfNode.canConvertToLong()) {
            selfId = selfNode.asLong();
        }
        if (selfId != 0 && userId == selfId) {
            return null;
        }

        JsonNode sender = event.path("sender");
        String nickname = sender.path("nickname").asText("");
        String card = sender.path("card").asText("");

        JsonNode message = event.get("message");
        Extraction parsed;
        if (message != null && message.isArray()) {
            parsed = fromArray(message, selfId);
        } else if (message != null && message.isTextual()) {
            parsed = fromCqString(message.asText(), selfId);
        } else {
            JsonNode raw = event.get("raw_message");
            if (raw == null || !raw.isTextual()) {
                return null;
            }
            parsed = fromCqString(raw.asText(), selfId);
        }

        String text = parsed.text().strip();
        if (text.isEmpty() && !(parsed.mentionsSelf() && messageType.equals("group"))) {
            return null;
        }

        Long groupId = null;
        if (messageType.equals("group")) {
            JsonNode gid = event.get("group_id");
            if (gid == null || !gid.canConvertToLong()) {
                return null;
            }
            groupId = gid.asLong();
        }
        Long messageId = null;
        JsonNode mid = event.get("message_id");
        if (mid != null && mid.canConvertToLong()) {
            messageId = mid.asLong();
        }

        return new IncomingMessage(
                messageType, userId, groupId, selfId, nickname, card, text, parsed.mentionsSelf(), messageId
        );
    }

    private static Extraction fromArray(JsonNode segments, long selfId) {
        StringBuilder sb = new StringBuilder();
        boolean mentionsSelf = false;
        for (JsonNode seg : segments) {
            if (!seg.isObject()) {
                continue;
            }
            String type = seg.path("type").asText("");
            JsonNode data = seg.path("data");
            switch (type) {
                case "text" -> sb.append(data.path("text").asText(""));
                case "at" -> {
                    String qq = data.path("qq").asText("");
                    if (qq.equals(Long.toString(selfId))) {
                        mentionsSelf = true;
                    } else if (qq.equals("all")) {
                        sb.append("@全体成员 ");
                    } else {
                        String name = data.path("name").asText("");
                        sb.append('@').append(name.isEmpty() ? qq : name).append(' ');
                    }
                }
                case "image" -> sb.append("[图片]");
                case "face" -> sb.append("[表情]");
                case "record" -> sb.append("[语音]");
                case "video" -> sb.append("[视频]");
                case "file" -> sb.append("[文件:").append(firstNonEmpty(data, "file", "name")).append(']');
                // reply 是引用消息的 id；其余是 QQ 小玩意，不传给 Claude
                case "reply", "rps", "dice", "poke", "markdown" -> {
                }
                default -> sb.append('[').append(type).append(']');
            }
        }
        return new Extraction(sb.toString(), mentionsSelf);
    }

    private static String firstNonEmpty(JsonNode data, String key1, String key2) {
        String a = data.path(key1).asText("");
        return a.isEmpty() ? data.path(key2).asText("") : a;
    }

    /** 解析 CQ 码格式（NapCat 消息格式设为 string 时）。 */
    private static Extraction fromCqString(String message, long selfId) {
        StringBuilder sb = new StringBuilder();
        boolean mentionsSelf = false;
        int pos = 0;
        Matcher m = CQ_RE.matcher(message);
        while (m.find()) {
            if (m.start() > pos) {
                sb.append(cqUnescape(message.substring(pos, m.start())));
            }
            String cqType = m.group(1);
            String paramString = m.group(2);
            String[] pairs = paramString.startsWith(",") ? paramString.substring(1).split(",") : new String[0];
            Map<String, String> params = new java.util.HashMap<>();
            for (String pair : pairs) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    params.put(pair.substring(0, eq), cqUnescape(pair.substring(eq + 1)));
                }
            }
            switch (cqType) {
                case "at" -> {
                    String qq = params.getOrDefault("qq", "");
                    if (qq.equals(Long.toString(selfId))) {
                        mentionsSelf = true;
                    } else if (qq.equals("all")) {
                        sb.append("@全体成员 ");
                    } else {
                        String name = params.get("name");
                        sb.append('@').append(name == null || name.isEmpty() ? qq : name).append(' ');
                    }
                }
                case "image" -> sb.append("[图片]");
                case "face" -> sb.append("[表情]");
                case "record" -> sb.append("[语音]");
                case "video" -> sb.append("[视频]");
                case "file" -> {
                    String f = params.getOrDefault("file", "");
                    if (f.isEmpty()) {
                        f = params.getOrDefault("name", "");
                    }
                    sb.append("[文件:").append(f).append(']');
                }
                case "reply", "rps", "dice", "poke", "markdown" -> {
                }
                default -> sb.append('[').append(cqType).append(']');
            }
            pos = m.end();
        }
        if (pos < message.length()) {
            sb.append(cqUnescape(message.substring(pos)));
        }
        return new Extraction(sb.toString(), mentionsSelf);
    }

    private static String cqUnescape(String text) {
        return text.replace("&amp;", "&")
                .replace("&#91;", "[")
                .replace("&#93;", "]")
                .replace("&#44;", ",");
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

    public static String buildPrompt(IncomingMessage msg, String text) {
        String header;
        if (msg.kind().equals("private")) {
            header = "[QQ私聊] 发送者：" + msg.senderName() + "（QQ " + msg.userId() + "）";
        } else {
            header = "[QQ群聊] 群号：" + msg.groupId() + "，发送者：" + msg.senderName() + "（QQ " + msg.userId() + "）";
        }
        return header + "\n" + text;
    }

    public static String commandOf(String text) {
        return COMMAND_ALIASES.get(text.strip().toLowerCase(Locale.ROOT));
    }
}

package cc.napcat.bridge.core;

import cc.napcat.bridge.model.IncomingMessage;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 将 OneBot 11 数组和 CQ 码事件转换为统一消息。
 */
public final class MessageParser {

    private MessageParser() {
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

}

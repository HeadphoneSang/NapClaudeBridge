package cc.napcat.bridge.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;

/** 两种传输方式共享的 OneBot 发送参数与回执规则。 */
public record OneBotAction(String name, ObjectNode params) {
    public static OneBotAction sendText(String kind, long targetId, String text) {
        boolean direct = kind.equals("private");
        ObjectNode params = JsonNodeFactory.instance.objectNode()
                .put(direct ? "user_id" : "group_id", targetId)
                .put("message", text);
        return new OneBotAction(direct ? "send_private_msg" : "send_group_msg", params);
    }

    public static boolean isOk(JsonNode data) {
        if (data == null || !data.isObject()) {
            return false;
        }
        String status = data.path("status").asText("").toLowerCase(Locale.ROOT);
        int retcode = data.path("retcode").asInt(-1);
        return status.equals("ok") || status.equals("async") || retcode == 0 || retcode == 1;
    }
}

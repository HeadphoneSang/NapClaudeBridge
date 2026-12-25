package cc.napcat.bridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.logging.Logger;

/**
 * 通过 NapCat 的 HTTP 服务器（OneBot 11 HTTP API：/send_private_msg、/send_group_msg）回复消息。
 */
public final class HttpMessenger implements Messenger {

    private static final Logger LOG = Logger.getLogger("bridge");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String apiUrl; // 不带结尾斜杠
    private final String token;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public HttpMessenger(String apiUrl, String token) {
        this.apiUrl = apiUrl.endsWith("/") ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
        this.token = token == null ? "" : token;
    }

    @Override
    public boolean sendText(String kind, long targetId, String text) {
        String action = kind.equals("private") ? "send_private_msg" : "send_group_msg";
        ObjectNode params = MAPPER.createObjectNode();
        if (kind.equals("private")) {
            params.put("user_id", targetId);
        } else {
            params.put("group_id", targetId);
        }
        params.put("message", text);
        return call(action, params);
    }

    private boolean call(String action, ObjectNode params) {
        try {
            String body = MAPPER.writeValueAsString(params);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(apiUrl + "/" + action))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (!token.isEmpty()) {
                builder.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String raw = resp.body();
            if (resp.statusCode() >= 400) {
                LOG.severe("NapCat API " + action + " 返回 HTTP " + resp.statusCode() + "：" + ClaudeRunner.truncate(raw, 300));
                return false;
            }
            JsonNode data = MAPPER.readTree(raw);
            if (data == null || !data.isObject() || !isOk(data)) {
                LOG.severe("NapCat API " + action + " 返回失败：" + ClaudeRunner.truncate(raw, 300));
                return false;
            }
            return true;
        } catch (Exception e) {
            LOG.severe("调用 NapCat API " + action + " 失败：" + e + "（检查 napcat.api.url 和 NapCat HTTP 服务器是否开启）");
            return false;
        }
    }

    static boolean isOk(JsonNode data) {
        String status = data.path("status").asText("").toLowerCase(Locale.ROOT);
        int retcode = data.path("retcode").asInt(-1);
        return status.equals("ok") || status.equals("async") || retcode == 0 || retcode == 1;
    }
}

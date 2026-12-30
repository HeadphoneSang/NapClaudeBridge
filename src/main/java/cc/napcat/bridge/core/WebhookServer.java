package cc.napcat.bridge.core;

import cc.napcat.bridge.config.Config;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * HTTP 上报服务：NapCat 的「HTTP客户端」把 OneBot 11 事件 POST 到 http://host:port/napcat。
 * 收到后立刻回 200（Claude 在后台线程里处理，回复通过 NapCat HTTP API 发出）。
 */
public final class WebhookServer {

    private static final Logger LOG = Logger.getLogger("bridge");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;

    private final Config cfg;
    private final Dispatcher dispatcher;
    private final HttpServer server;

    public WebhookServer(Config cfg, Dispatcher dispatcher) throws IOException {
        this.cfg = cfg;
        this.dispatcher = dispatcher;
        this.server = HttpServer.create(new InetSocketAddress(cfg.httpHost, cfg.httpPort), 0);
        this.server.createContext("/", this::handle);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String method = ex.getRequestMethod();
            String path = stripTrailingSlash(ex.getRequestURI().getPath());

            if (method.equals("GET")) {
                if (path.equals("/health")) {
                    sendJson(ex, 200, "{\"status\":\"ok\",\"mode\":\"http\"}");
                } else {
                    sendJson(ex, 404, "{\"error\":\"not found\"}");
                }
                return;
            }
            if (!method.equals("POST")) {
                sendJson(ex, 405, "{\"error\":\"method not allowed\"}");
                return;
            }

            String expectedPath = stripTrailingSlash(cfg.httpPath);
            if (expectedPath.isEmpty()) {
                expectedPath = "/";
            }
            if (!path.equals(expectedPath)) {
                sendJson(ex, 404, "{\"error\":\"not found\"}");
                return;
            }
            if (!tokenOk(ex)) {
                LOG.warning("收到 token 不匹配的 webhook 请求，已拒绝（来自 " + ex.getRemoteAddress() + "）");
                sendJson(ex, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            byte[] body = ex.getRequestBody().readAllBytes();
            if (body.length == 0) {
                sendJson(ex, 400, "{\"error\":\"empty body\"}");
                return;
            }
            if (body.length > MAX_BODY_BYTES) {
                sendJson(ex, 413, "{\"error\":\"body too large\"}");
                return;
            }
            JsonNode event;
            try {
                event = MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
            } catch (Exception e) {
                sendJson(ex, 400, "{\"error\":\"invalid json\"}");
                return;
            }
            if (event == null || !event.isObject()) {
                sendJson(ex, 400, "{\"error\":\"invalid event\"}");
                return;
            }
            try {
                dispatcher.submit(event);
            } catch (Exception e) {
                LOG.log(Level.SEVERE, "处理 webhook 事件失败", e);
            }
            sendJson(ex, 200, "{\"status\":\"ok\"}");
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "处理 HTTP 请求失败", e);
            try {
                sendJson(ex, 500, "{\"error\":\"internal error\"}");
            } catch (Exception ignored) {
            }
        } finally {
            ex.close();
        }
    }

    private boolean tokenOk(HttpExchange ex) {
        String expected = cfg.webhookToken;
        if (expected.isEmpty()) {
            return true;
        }
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth != null && auth.startsWith("Bearer ") && constantTimeEquals(auth.substring(7).strip(), expected)) {
            return true;
        }
        String token = queryParam(ex.getRequestURI().getRawQuery(), "access_token");
        return token != null && constantTimeEquals(token, expected);
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String queryParam(String rawQuery, String name) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            try {
                String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                if (key.equals(name)) {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return null;
    }

    private static String stripTrailingSlash(String path) {
        if (path == null) {
            return "";
        }
        String p = path;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}

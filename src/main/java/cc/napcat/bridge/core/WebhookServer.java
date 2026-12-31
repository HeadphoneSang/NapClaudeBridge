package cc.napcat.bridge.core;

import cc.napcat.bridge.config.Config;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.timeout.ReadTimeoutHandler;

import java.io.IOException;
import java.net.URI;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;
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
    private final NioEventLoopGroup group = new NioEventLoopGroup(2);
    private Channel server;

    public WebhookServer(Config cfg, Dispatcher dispatcher) {
        this.cfg = cfg;
        this.dispatcher = dispatcher;
    }

    public int port() {
        return ((InetSocketAddress) server.localAddress()).getPort();
    }

    public void start() throws IOException {
        var bind = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new ReadTimeoutHandler(30), new HttpServerCodec(),
                                new HttpObjectAggregator(MAX_BODY_BYTES), new Requests());
                    }
                }).bind(cfg.httpHost, cfg.httpPort).awaitUninterruptibly();
        if (!bind.isSuccess()) {
            stop();
            throw new IOException("HTTP bind failed", bind.cause());
        }
        server = bind.channel();
    }

    public void awaitClose() throws InterruptedException {
        server.closeFuture().sync();
    }

    public void stop() {
        group.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private final class Requests extends SimpleChannelInboundHandler<FullHttpRequest> {
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
            if (!request.decoderResult().isSuccess()) {
                sendJson(ctx, request, 400, "{\"error\":\"bad request\"}");
                return;
            }
            handle(ctx, request);
        }

        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    private void handle(ChannelHandlerContext ctx, FullHttpRequest ex) {
        try {
            String method = ex.method().name();
            String path;
            try {
                path = stripTrailingSlash(URI.create(ex.uri()).getPath());
            } catch (IllegalArgumentException e) {
                sendJson(ctx, ex, 400, "{\"error\":\"bad request\"}");
                return;
            }

            if (method.equals("GET")) {
                if (path.equals("/health")) {
                    sendJson(ctx, ex, 200, "{\"status\":\"ok\",\"mode\":\"http\"}");
                } else {
                    sendJson(ctx, ex, 404, "{\"error\":\"not found\"}");
                }
                return;
            }
            if (!method.equals("POST")) {
                sendJson(ctx, ex, 405, "{\"error\":\"method not allowed\"}");
                return;
            }

            String expectedPath = stripTrailingSlash(cfg.httpPath);
            if (expectedPath.isEmpty()) {
                expectedPath = "/";
            }
            if (!path.equals(expectedPath)) {
                sendJson(ctx, ex, 404, "{\"error\":\"not found\"}");
                return;
            }
            if (!tokenOk(ex)) {
                LOG.warning("收到 token 不匹配的 webhook 请求，已拒绝（来自 " + ctx.channel().remoteAddress() + "）");
                sendJson(ctx, ex, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            if (!ex.content().isReadable()) {
                sendJson(ctx, ex, 400, "{\"error\":\"empty body\"}");
                return;
            }
            JsonNode event;
            try {
                event = MAPPER.readTree(ex.content().toString(StandardCharsets.UTF_8));
            } catch (Exception e) {
                sendJson(ctx, ex, 400, "{\"error\":\"invalid json\"}");
                return;
            }
            if (event == null || !event.isObject()) {
                sendJson(ctx, ex, 400, "{\"error\":\"invalid event\"}");
                return;
            }
            try {
                dispatcher.submit(event);
            } catch (Exception e) {
                LOG.log(Level.SEVERE, "处理 webhook 事件失败", e);
            }
            sendJson(ctx, ex, 200, "{\"status\":\"ok\"}");
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "处理 HTTP 请求失败", e);
            sendJson(ctx, ex, 500, "{\"error\":\"internal error\"}");
        }
    }

    private boolean tokenOk(FullHttpRequest ex) {
        String expected = cfg.webhookToken;
        if (expected.isEmpty()) {
            return true;
        }
        String auth = ex.headers().get("Authorization");
        if (auth != null && auth.startsWith("Bearer ") && constantTimeEquals(auth.substring(7).strip(), expected)) {
            return true;
        }
        String token = queryParam(URI.create(ex.uri()).getRawQuery(), "access_token");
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

    private static void sendJson(ChannelHandlerContext ctx, FullHttpRequest request, int status, String json) {
        var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status),
                Unpooled.copiedBuffer(json, StandardCharsets.UTF_8));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
        HttpUtil.setContentLength(response, response.content().readableBytes());
        boolean keepAlive = request.decoderResult().isSuccess() && HttpUtil.isKeepAlive(request);
        HttpUtil.setKeepAlive(response, keepAlive);
        var write = ctx.writeAndFlush(response);
        if (!keepAlive) write.addListener(ChannelFutureListener.CLOSE);
    }
}

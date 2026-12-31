package cc.napcat.bridge.messenger;

import cc.napcat.bridge.model.OneBotAction;
import cc.napcat.bridge.util.TextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.pool.AbstractChannelPoolHandler;
import io.netty.channel.pool.SimpleChannelPool;
import io.netty.handler.codec.http.*;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * 通过 NapCat 的 HTTP 服务器（OneBot 11 HTTP API：/send_private_msg、/send_group_msg）回复消息。
 */
public final class HttpMessenger implements Messenger, AutoCloseable {

    private static final Logger LOG = Logger.getLogger("bridge");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String apiUrl; // 不带结尾斜杠
    private final String token;
    private final NioEventLoopGroup group = new NioEventLoopGroup(1);
    private final SimpleChannelPool pool;

    public HttpMessenger(String apiUrl, String token) {
        this.apiUrl = apiUrl.endsWith("/") ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
        this.token = token == null ? "" : token;
        var bootstrap = NettyClient.bootstrap(group, URI.create(apiUrl), new ChannelInitializer<Channel>() {
            protected void initChannel(Channel ch) {
                ch.pipeline().addLast(new Responses());
            }
        });
        pool = new SimpleChannelPool(bootstrap, new AbstractChannelPoolHandler() {
            public void channelCreated(Channel ch) throws Exception {
                ch.pipeline().addLast(bootstrap.config().handler());
            }
        });
    }

    @Override
    public void close() {
        pool.close();
        group.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private record Reply(int status, String body, boolean reusable) {}

    // 每条连接同时只处理一个请求，超时后丢弃连接，避免迟到的响应被下一次调用接收。
    private static final class Responses extends SimpleChannelInboundHandler<FullHttpResponse> {
        volatile CompletableFuture<Reply> pending;

        protected void channelRead0(ChannelHandlerContext ctx, FullHttpResponse response) {
            var future = pending;
            if (future == null || !response.decoderResult().isSuccess()) {
                ctx.close();
                return;
            }
            future.complete(new Reply(response.status().code(),
                    response.content().toString(StandardCharsets.UTF_8), HttpUtil.isKeepAlive(response)));
        }

        public void channelInactive(ChannelHandlerContext ctx) {
            var future = pending;
            if (future != null) future.completeExceptionally(new java.io.IOException("HTTP connection closed"));
        }

        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    private Reply post(URI uri, byte[] body) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        var acquisition = pool.acquire();
        Channel ch;
        try {
            ch = acquisition.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            acquisition.addListener(f -> {
                if (f.isSuccess()) pool.release(acquisition.getNow());
            });
            throw e;
        }
        boolean reusable = false;
        var handler = ch.pipeline().get(Responses.class);
        try {
            var future = new CompletableFuture<Reply>();
            handler.pending = future;
            if (!ch.isActive()) throw new java.io.IOException("HTTP connection closed");
            var headers = new DefaultHttpHeaders();
            headers.set(HttpHeaderNames.HOST, uri.getRawAuthority());
            headers.set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
            if (!token.isEmpty()) headers.set(HttpHeaderNames.AUTHORIZATION, "Bearer " + token);
            var request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST,
                    uri.getRawPath(), Unpooled.wrappedBuffer(body));
            request.headers().set(headers);
            ch.writeAndFlush(request).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            Reply reply = future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            reusable = reply.reusable();
            return reply;
        } finally {
            handler.pending = null;
            if (!reusable) ch.close();
            pool.release(ch);
        }
    }

    @Override
    public boolean sendText(String kind, long targetId, String text) {
        OneBotAction action = OneBotAction.sendText(kind, targetId, text);
        return call(action.name(), action.params());
    }

    private boolean call(String action, ObjectNode params) {
        try {
            Reply resp = post(URI.create(apiUrl + "/" + action), MAPPER.writeValueAsBytes(params));
            String raw = resp.body();
            if (resp.status() >= 400) {
                LOG.severe("NapCat API " + action + " 返回 HTTP " + resp.status() + "：" + TextUtils.truncate(raw, 300));
                return false;
            }
            JsonNode data = MAPPER.readTree(raw);
            if (!OneBotAction.isOk(data)) {
                LOG.severe("NapCat API " + action + " 返回失败：" + TextUtils.truncate(raw, 300));
                return false;
            }
            return true;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.severe("调用 NapCat API " + action + " 失败：" + e + "（检查 napcat.api.url 和 NapCat HTTP 服务器是否开启）");
            return false;
        }
    }
}

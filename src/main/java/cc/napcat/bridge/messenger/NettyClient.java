package cc.napcat.bridge.messenger;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;

import java.net.URI;

final class NettyClient {
    static final int LIMIT = 8 * 1024 * 1024;

    static Bootstrap bootstrap(EventLoopGroup group, URI uri, ChannelHandler initializer) {
        boolean tls = "wss".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() < 0 ? (tls ? 443 : 80) : uri.getPort();
        return new Bootstrap().group(group).channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                .remoteAddress(uri.getHost(), port)
                .handler(new ChannelInitializer<Channel>() {
                    protected void initChannel(Channel ch) throws Exception {
                        if (tls) {
                            var ssl = SslContextBuilder.forClient().sslProvider(SslProvider.JDK)
                                    .endpointIdentificationAlgorithm("HTTPS").build();
                            ch.pipeline().addLast(ssl.newHandler(ch.alloc(), uri.getHost(), port));
                        }
                        ch.pipeline().addLast(new HttpClientCodec(), new HttpObjectAggregator(LIMIT), initializer);
                    }
                });
    }
}

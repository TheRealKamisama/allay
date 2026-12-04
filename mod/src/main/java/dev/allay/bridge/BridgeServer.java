package dev.allay.bridge;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Consumer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WebSocket server for one bridge. Netty threads only authenticate, parse and write; all game work happens in
 * the {@link Dispatcher}'s host on the game thread.
 */
public final class BridgeServer {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/bridge");
    private static final AttributeKey<Principal> PRINCIPAL = AttributeKey.valueOf("allaymcp.principal");
    private static final AttributeKey<Session> SESSION = AttributeKey.valueOf("allaymcp.session");

    public record Settings(
            String name,
            String bindAddress,
            int port,
            String path,
            int maxFrameBytes,
            double readRatePerSecond,
            double actRatePerSecond,
            boolean allowBrowserOrigins) {}

    private final Settings settings;
    private final TokenStore tokens;
    private final Dispatcher<?> dispatcher;
    private final Set<Session> sessions = new CopyOnWriteArraySet<>();
    private final Consumer<Session> onOpen;
    private final Consumer<Session> onClose;
    private @Nullable EventLoopGroup boss;
    private @Nullable EventLoopGroup workers;
    private @Nullable Channel serverChannel;

    public BridgeServer(Settings settings, TokenStore tokens, Dispatcher<?> dispatcher,
            Consumer<Session> onOpen, Consumer<Session> onClose) {
        this.settings = settings;
        this.tokens = tokens;
        this.dispatcher = dispatcher;
        this.onOpen = onOpen;
        this.onClose = onClose;
    }

    public Set<Session> sessions() {
        return sessions;
    }

    /** Binds the port; returns the actual bound port (useful when configured as 0). */
    public int start() throws InterruptedException {
        boss = new NioEventLoopGroup(1, new DefaultThreadFactory("allaymcp-" + settings.name() + "-accept", true));
        workers = new NioEventLoopGroup(2, new DefaultThreadFactory("allaymcp-" + settings.name() + "-io", true));
        ServerBootstrap b = new ServerBootstrap()
                .group(boss, workers)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast(new HttpServerCodec())
                                .addLast(new HttpObjectAggregator(16 * 1024))
                                .addLast(new AuthHandler())
                                .addLast(new WebSocketServerProtocolHandler(WebSocketServerProtocolConfig.newBuilder()
                                        .websocketPath(settings.path())
                                        .maxFramePayloadLength(settings.maxFrameBytes())
                                        .handleCloseFrames(true)
                                        .build()))
                                .addLast(new FrameHandler());
                    }
                });
        serverChannel = b.bind(new InetSocketAddress(settings.bindAddress(), settings.port())).sync().channel();
        int port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
        LOG.info("Allay {} bridge listening on ws://{}:{}{}", settings.name(), settings.bindAddress(), port, settings.path());
        return port;
    }

    public void stop() {
        for (Session s : sessions) s.close();
        sessions.clear();
        if (serverChannel != null) serverChannel.close().syncUninterruptibly();
        if (boss != null) boss.shutdownGracefully();
        if (workers != null) workers.shutdownGracefully();
        serverChannel = null;
    }

    public boolean isRunning() {
        return serverChannel != null && serverChannel.isOpen();
    }

    /** Validates path, origin and bearer token on the HTTP upgrade request; rejects with a plain HTTP status. */
    private final class AuthHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
        AuthHandler() {
            super(false);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
            String uri = req.uri();
            int q = uri.indexOf('?');
            String path = q >= 0 ? uri.substring(0, q) : uri;
            if (!path.equals(settings.path())) {
                reject(ctx, req, HttpResponseStatus.NOT_FOUND, "Allay bridge: connect with a WebSocket to " + settings.path());
                return;
            }
            String origin = req.headers().get(HttpHeaderNames.ORIGIN);
            if (origin != null && !settings.allowBrowserOrigins()) {
                // Browsers always send Origin; agents/CLI clients don't. Blocks drive-by web pages.
                reject(ctx, req, HttpResponseStatus.FORBIDDEN, "browser origins are not allowed");
                return;
            }
            Principal p = tokens.authenticate(TokenStore.bearer(req.headers().get(HttpHeaderNames.AUTHORIZATION)));
            if (p == null) {
                LOG.warn("Allay {} bridge: rejected connection from {} (bad or missing token)", settings.name(), ctx.channel().remoteAddress());
                reject(ctx, req, HttpResponseStatus.UNAUTHORIZED, "missing or invalid bearer token");
                return;
            }
            ctx.channel().attr(PRINCIPAL).set(p);
            ctx.pipeline().remove(this);
            ctx.fireChannelRead(req);
        }

        private void reject(ChannelHandlerContext ctx, FullHttpRequest req, HttpResponseStatus status, String msg) {
            req.release();
            var res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.copiedBuffer(msg, StandardCharsets.UTF_8));
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
            res.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, res.content().readableBytes());
            ctx.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
        }
    }

    private final class FrameHandler extends SimpleChannelInboundHandler<WebSocketFrame> {
        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                Channel ch = ctx.channel();
                Session s = new Session(ch.attr(PRINCIPAL).get(), new Session.Outbound() {
                    @Override
                    public void send(String text) {
                        ch.writeAndFlush(new TextWebSocketFrame(text));
                    }

                    @Override
                    public boolean isOpen() {
                        return ch.isActive();
                    }

                    @Override
                    public void close() {
                        ch.close();
                    }
                }, settings.readRatePerSecond(), settings.actRatePerSecond());
                ch.attr(SESSION).set(s);
                sessions.add(s);
                LOG.info("Allay {} bridge: '{}' connected from {}", settings.name(), s.principal().name(), ch.remoteAddress());
                onOpen.accept(s);
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) {
            Session s = ctx.channel().attr(SESSION).get();
            if (s == null) return;
            if (frame instanceof TextWebSocketFrame text) {
                dispatcher.handle(s, text.text());
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            Session s = ctx.channel().attr(SESSION).getAndSet(null);
            if (s != null) {
                sessions.remove(s);
                s.cancelAll();
                onClose.accept(s);
                LOG.info("Allay {} bridge: '{}' disconnected", settings.name(), s.principal().name());
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.debug("Allay bridge channel error: {}", cause.toString());
            ctx.close();
        }
    }
}

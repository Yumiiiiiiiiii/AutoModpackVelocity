package pl.skidam.automodpack_velocity.proxy.handler;

import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import com.velocitypowered.proxy.VelocityServer;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.util.ReferenceCountUtil;
import pl.skidam.automodpack_velocity.Constants;
import pl.skidam.automodpack_velocity.protocol.netty.TrafficShaper;
import pl.skidam.automodpack_velocity.protocol.netty.detectors.AMMHDetector;
import pl.skidam.automodpack_velocity.protocol.netty.detectors.HAProxyDetector;
import pl.skidam.automodpack_velocity.protocol.netty.detectors.MatchResult;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static pl.skidam.automodpack_velocity.Constants.logger;
import static pl.skidam.automodpack_velocity.Constants.*;
import static pl.skidam.automodpack_velocity.proxy.TcpProxy.closeOnFlush;
import static pl.skidam.automodpack_velocity.utils.VelocityHelper.getServersToTry;

public class ProxyFrontendHandler extends ByteToMessageDecoder {
    private boolean proxyCheckFinished = false;
    private ByteBuf originalBuffer = null;

    private Channel backendChannel;

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        if (!proxyCheckFinished) {
            MatchResult res = handleProxyCheck(ctx, in);
            if (res == MatchResult.PARTIAL) {
                return;
            }
            proxyCheckFinished = true;
        }

        handleMagicCheck(ctx, in, out);
    }

    private MatchResult handleProxyCheck(ChannelHandlerContext ctx, ByteBuf in) {
        if (!(proxyServer instanceof VelocityServer velocity) || !velocity.getConfiguration().isProxyProtocol()) {
            return MatchResult.MISMATCH;
        }
        MatchResult result = HAProxyDetector.check(in);
        if (result != MatchResult.MATCHED) {
            return result;
        }

        HAProxyDetector.DecodeResult decodeResult = HAProxyDetector.decode(in);
        if (decodeResult == null) return MatchResult.PARTIAL;
        if (decodeResult.message() == null) return MatchResult.MISMATCH;

        onProxyMatch(ctx, in, decodeResult);
        return MatchResult.MATCHED;
    }

    private void handleMagicCheck(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        MatchResult result = AMMHDetector.check(in);
        if (result != MatchResult.MATCHED) {
            if (result == MatchResult.MISMATCH) onMagicMismatch(ctx, in, out);
            return;
        }

        AMMHDetector.DecodeResult decodeResult = AMMHDetector.decode(in);
        if (decodeResult == null) return;
        if (decodeResult.hostname() == null || in.readableBytes() != decodeResult.consumedBytes()) {
            debug("AutoModpack rejected malformed AMMH from {}", ctx.channel().remoteAddress());
            in.skipBytes(in.readableBytes());
            ctx.close();
            return;
        }

        onMagicMatch(ctx, in, decodeResult);
    }

    private void onProxyMatch(ChannelHandlerContext ctx, ByteBuf in, HAProxyDetector.DecodeResult result) {
        HAProxyMessage msg = result.message();
        try {
            appendConsumedBytes(ctx, in.readRetainedSlice(result.consumedBytes()));

        } catch (Exception e) {
            logger.error("Error processing HAProxy message", e);
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    private void onMagicMatch(ChannelHandlerContext ctx, ByteBuf in, AMMHDetector.DecodeResult result) {
        in.skipBytes(result.consumedBytes());
        debug("AutoModpack AMMH received host={} from {}", result.hostname(), ctx.channel().remoteAddress());

        // Retrieve list of backend servers Velocity will attempt to connect them to based on the hostname
        List<String> serversToTry = getServersToTry(result.hostname());

        safeReleaseOriginalBuffer();

        // Claim this channel striping all Velocity handlers before any async work.
        // This prevents read-timeout, minecraft-decoder, and handler from killing the channel
        stripVelocityHandlers(ctx);

        Channel clientChannel = ctx.channel();
        clientChannel.config().setAutoRead(false); // pause until backend ready

        // After handshake completes in onMagicMatch, replace FrontendHandler with a
        // simple forwarding handler that stays in the pipeline (so traffic shaper sees everything):
        ctx.pipeline().replace(this, MOD_ID + "_forwarder", new Forwarder());

        tryNextServer(clientChannel, serversToTry, 0, result.hostname());
    }

    class Forwarder extends SimpleChannelInboundHandler<ByteBuf> {

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
            Channel backend = backendChannel;
            if (backend != null && backend.isActive()) {
                backend.writeAndFlush(msg.retain()).addListener(future -> {
                    if (!future.isSuccess()) closeOnFlush(ctx.channel());
                });
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            if (backendChannel != null && backendChannel.isActive()) {
                backendChannel.config().setAutoRead(ctx.channel().isWritable());
            }
            ctx.fireChannelWritabilityChanged();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            Channel bc = backendChannel;
            backendChannel = null;
            if (bc != null) closeOnFlush(bc);
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            debug("AutoModpack client stream failed ({})", cause.getClass().getSimpleName());
            Channel bc = backendChannel;
            backendChannel = null;
            if (bc != null) closeOnFlush(bc);
            closeOnFlush(ctx.channel());
        }
    }

    private void tryNextServer(Channel clientChannel, List<String> serversToTry, int index, String hostname) {
        if (!clientChannel.isActive()) return;
        if (index >= serversToTry.size()) {
            debug("AutoModpack exhausted {} backends for host '{}'", serversToTry.size(), hostname);
            clientChannel.close();
            return;
        }

        String serverName = serversToTry.get(index);
        Optional<RegisteredServer> registered = proxyServer.getServer(serverName);
        if (registered.isEmpty()) {
            tryNextServer(clientChannel, serversToTry, index + 1, hostname); // recurse to next
            return;
        }

        ServerInfo serverInfo = registered.get().getServerInfo();
        InetSocketAddress serverAddress = serverInfo.getAddress();

        // Sync can start before login (for a saved pack). The game port is the canonical
        // candidate on a cache miss when the backend shares its Minecraft listener.
        Integer amPort = backendPortCache.get(serverAddress);
        tryEndpoint(clientChannel, serversToTry, index, hostname, serverAddress, amPort);
    }

    private void tryEndpoint(Channel clientChannel, List<String> serversToTry, int index, String hostname,
                             InetSocketAddress serverAddress, Integer port) {
        if (!clientChannel.isActive()) return;
        boolean dedicated = port != null && port != -1 && port != serverAddress.getPort();
        InetSocketAddress endpoint = !dedicated ? serverAddress
                : serverAddress.isUnresolved() ? InetSocketAddress.createUnresolved(serverAddress.getHostString(), port)
                : new InetSocketAddress(serverAddress.getAddress(), port);
        Runnable retry = () -> {
            if (dedicated) {
                backendPortCache.invalidate(serverAddress, port);
                tryEndpoint(clientChannel, serversToTry, index, hostname, serverAddress, -1);
            } else {
                tryNextServer(clientChannel, serversToTry, index + 1, hostname);
            }
        };
        debug("AutoModpack trying host={} backend={} endpoint={} cachedPort={}",
                hostname, serversToTry.get(index), endpoint, port);
        Bootstrap b = (proxyConfig.port == -1 && proxyServer instanceof VelocityServer velocity
                ? velocity.createBootstrap(clientChannel.eventLoop())
                : new Bootstrap().group(clientChannel.eventLoop()).channel(clientChannel.getClass())
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, proxyServer.getConfiguration().getConnectTimeout()))
                .option(ChannelOption.AUTO_READ, false)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addFirst("traffic-shaper",
                                TrafficShaper.trafficShaper.getTrafficShapingHandler()
                        );
                        ch.pipeline().addLast(new ProxyBackendHandler(clientChannel, retry));
                    }
                });

        b.connect(endpoint).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                debug("AutoModpack TCP connect failed endpoint={} ({}); retrying",
                        endpoint, future.cause().getClass().getSimpleName());
                retry.run();
                return;
            }
            if (!clientChannel.isActive()) {
                future.channel().close();
                return;
            }

            backendChannel = future.channel();
            Channel backend = backendChannel;
            backend.pipeline().get(ProxyBackendHandler.class).expectMagic(backend);

            byte[] hostBytes = hostname.getBytes(StandardCharsets.UTF_8);
            ByteBuf ammh = backendChannel.alloc().buffer(6 + hostBytes.length);
            ammh.writeInt(Constants.MAGIC_AMMH);
            ammh.writeShort(hostBytes.length);
            ammh.writeBytes(hostBytes);
            backend.writeAndFlush(ammh).addListener(write -> {
                if (write.isSuccess()) backend.config().setAutoRead(clientChannel.isWritable());
                else backend.close();
            });
        });
    }

    private void stripVelocityHandlers(ChannelHandlerContext ctx) {
        ctx.pipeline().toMap().forEach((name, handler) -> {
            if (handler == this) return;
            ctx.pipeline().remove(handler);
        });
    }

    private void onMagicMismatch(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        boolean isSharedPort = proxyConfig.port == -1;
        if (isSharedPort) {
            fallbackToOriginalPipeline(ctx, in, out);
        } else {
            // Not a shared-port and no AMMH magic — unknown client, just close.
            in.skipBytes(in.readableBytes());
            ctx.close();
        }
    }

    private void fallbackToOriginalPipeline(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        ByteBuf payload = reconstructPayload(ctx, in);
        out.add(payload);
        ctx.pipeline().remove(this);
    }

    private ByteBuf reconstructPayload(ChannelHandlerContext ctx, ByteBuf in) {
        if (originalBuffer == null) {
            return in.readRetainedSlice(in.readableBytes());
        }

        CompositeByteBuf composite = ctx.alloc().compositeBuffer();
        // Add originalBuffer (Proxy header bytes)
        composite.addComponent(true, originalBuffer);

        // originalBuffer ownership is now with the Composite.
        // We null it out so we don't accidentally release it again in channelInactive.
        originalBuffer = null;

        // Add the current buffer content
        composite.addComponent(true, in.readRetainedSlice(in.readableBytes()));
        return composite;
    }

    private void appendConsumedBytes(ChannelHandlerContext ctx, ByteBuf consumed) {
        if (originalBuffer == null) {
            originalBuffer = consumed;
            return;
        }

        if (originalBuffer instanceof CompositeByteBuf) {
            ((CompositeByteBuf) originalBuffer).addComponent(true, consumed);
        } else {
            CompositeByteBuf composite = ctx.alloc().compositeBuffer();
            composite.addComponent(true, originalBuffer);
            composite.addComponent(true, consumed);
            originalBuffer = composite;
        }
    }

    private void safeReleaseOriginalBuffer() {
        if (originalBuffer != null) {
            originalBuffer.release();
            originalBuffer = null;
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        safeReleaseOriginalBuffer();
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        logger.warn("Pipeline handler ProxyFrontendHandler exception: {}", cause.getMessage());
        closeOnFlush(ctx.channel());
    }
}

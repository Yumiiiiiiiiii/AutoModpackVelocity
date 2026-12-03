package pl.skidam.automodpack_velocity.proxy.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.concurrent.ScheduledFuture;

import java.util.concurrent.TimeUnit;

import static pl.skidam.automodpack_velocity.Constants.MAGIC_AMOK;
import static pl.skidam.automodpack_velocity.Constants.debug;
import static pl.skidam.automodpack_velocity.proxy.TcpProxy.closeOnFlush;

final class ProxyBackendHandler extends SimpleChannelInboundHandler<ByteBuf> {
    private final Channel client;
    private final Runnable retry;
    private ScheduledFuture<?> timeout;
    private int reply;
    private int replyLength;
    private boolean accepted;

    ProxyBackendHandler(Channel client, Runnable retry) {
        this.client = client;
        this.retry = retry;
    }

    void expectMagic(Channel backend) {
        timeout = backend.eventLoop().schedule(() -> {
            debug("AutoModpack AMOK timed out from {}", backend.remoteAddress());
            backend.close();
        }, 5, TimeUnit.SECONDS);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
        if (!accepted) {
            while (replyLength < Integer.BYTES && msg.isReadable()) {
                reply = (reply << 8) | msg.readUnsignedByte();
                replyLength++;
            }
            if (replyLength < Integer.BYTES) return;
            if (reply != MAGIC_AMOK || msg.isReadable()) {
                debug("AutoModpack rejected invalid AMOK from {}", ctx.channel().remoteAddress());
                ctx.close();
                return;
            }
            accepted = true;
            cancelTimeout();
            debug("AutoModpack AMOK accepted from {}, relaying end-to-end TLS", ctx.channel().remoteAddress());
            client.writeAndFlush(client.alloc().buffer(Integer.BYTES).writeInt(reply)).addListener(future -> {
                if (future.isSuccess()) {
                    client.config().setAutoRead(ctx.channel().isWritable());
                } else {
                    ctx.close();
                }
            });
            return;
        }

        if (client.isActive()) {
            client.writeAndFlush(msg.retain()).addListener(future -> {
                if (!future.isSuccess()) ctx.close();
            });
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        if (accepted) client.config().setAutoRead(ctx.channel().isWritable());
        ctx.fireChannelWritabilityChanged();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        boolean awaitingReply = timeout != null;
        cancelTimeout();
        if (accepted) {
            debug("AutoModpack backend stream closed {}", ctx.channel().remoteAddress());
            closeOnFlush(client);
        } else if (awaitingReply && client.isActive()) {
            retry.run();
        }
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        debug("AutoModpack backend stream failed {} ({})", ctx.channel().remoteAddress(),
                cause.getClass().getSimpleName());
        ctx.close();
    }

    private void cancelTimeout() {
        if (timeout != null) {
            timeout.cancel(false);
            timeout = null;
        }
    }
}

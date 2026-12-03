package pl.skidam.automodpack_velocity.proxy.handler;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.backend.VelocityServerConnection;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.packet.LoginPluginMessagePacket;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

import java.net.InetSocketAddress;
import java.util.regex.Pattern;

import static pl.skidam.automodpack_velocity.Constants.*;
import static pl.skidam.automodpack_velocity.utils.VelocityHelper.advertisedHost;

public class AutoModpackDataHandler extends ChannelInboundHandlerAdapter {
    private static final String HANDSHAKE_CHANNEL = MOD_ID + ":handshake";
    private static final Pattern VERSION = Pattern.compile("[0-9][0-9A-Za-z.+_-]{0,63}");

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof LoginPluginMessagePacket packet)) {
            ctx.fireChannelRead(msg);
            return;
        }

        debug("Backend login query channel={}", packet.getChannel());
        if (proxyConfig.debug && HANDSHAKE_CHANNEL.equals(packet.getChannel())) {
            logBackendVersion(packet);
        }
        if (!proxyConfig.proxyHost || !LOGIN_CHANNEL_DATA.equals(packet.getChannel())) {
            ctx.fireChannelRead(msg);
            return;
        }

        MinecraftConnection connection = ctx.pipeline().get(MinecraftConnection.class);
        if (connection == null || !(connection.getAssociation() instanceof VelocityServerConnection backend)) {
            reject(ctx, packet, "missing Velocity backend association");
            return;
        }

        InetSocketAddress address = backend.getServerInfo().getAddress();
        String virtualHost = backend.getPlayer().getVirtualHost().map(InetSocketAddress::getHostString).orElse("");
        ByteBuf replacement = null;
        LoginPluginMessagePacket rewritten;
        try {
            ByteBuf payload = packet.content().duplicate();
            JsonObject data = JsonParser.parseString(ProtocolUtils.readString(payload)).getAsJsonObject();
            if (payload.isReadable()) {
                throw new IllegalArgumentException("trailing packet data");
            }
            boolean current = data.has("connectionMode") || data.has("endpointHost") || data.has("endpointPort");
            if (current && !"MAGIC".equals(data.get("connectionMode").getAsString())) {
                debug("Passing through non-MAGIC AutoModpack 5 login query for {}", address);
                ctx.fireChannelRead(msg);
                return;
            }

            String portField = current ? "endpointPort" : "port";
            String hostField = current ? "endpointHost" : "address";
            int backendPort = data.getAsJsonPrimitive(portField).getAsBigDecimal().intValueExact();
            if (backendPort != -1 && (backendPort < 1 || backendPort > 65535)) {
                throw new IllegalArgumentException("invalid backend port");
            }
            String host = advertisedHost(virtualHost, proxyConfig.address);
            data.addProperty(hostField, host);
            data.addProperty(portField, proxyConfig.port);
            if (!current) {
                data.addProperty("requiresMagic", true);
            }

            replacement = ctx.alloc().buffer();
            ProtocolUtils.writeString(replacement, data.toString());
            rewritten = new LoginPluginMessagePacket(packet.getId(), packet.getChannel(), replacement);
            backendPortCache.put(address, backendPort);
            debug("AutoModpack login schema={} virtualHost={} backend={} advertisedHost={} advertisedPort={}",
                    current ? "5.x" : "4.x", virtualHost, address, host, proxyConfig.port);
        } catch (RuntimeException e) {
            if (replacement != null) {
                replacement.release();
            }
            reject(ctx, packet, "invalid AutoModpack login data");
            return;
        }
        packet.release();
        ctx.fireChannelRead(rewritten);
    }

    private static void reject(ChannelHandlerContext ctx, LoginPluginMessagePacket packet, String reason) {
        logger.warn("Closing backend login {}: {}", ctx.channel().remoteAddress(), reason);
        packet.release();
        ctx.close();
    }

    private static void logBackendVersion(LoginPluginMessagePacket packet) {
        try {
            JsonObject handshake = JsonParser.parseString(ProtocolUtils.readString(packet.content().duplicate()))
                    .getAsJsonObject();
            String version = handshake.get("amVersion").getAsString();
            if (VERSION.matcher(version).matches()) {
                debug("AutoModpack login handshake backendVersion={}", version);
            }
        } catch (RuntimeException e) {
            debug("AutoModpack login handshake version unavailable");
        }
    }
}

package pl.skidam.automodpack_velocity.proxy.handler;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.config.ProxyConfig;
import com.velocitypowered.api.proxy.server.ServerInfo;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.backend.VelocityServerConnection;
import com.velocitypowered.proxy.connection.client.ConnectedPlayer;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.packet.LoginPluginMessagePacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.helpers.NOPLogger;
import pl.skidam.automodpack_velocity.cache.BackendPortCache;
import pl.skidam.automodpack_velocity.config.Jsons;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static pl.skidam.automodpack_velocity.Constants.*;

class AutoModpackDataHandlerTest {
    @TempDir
    Path tempDir;
    private ChannelHandlerContext ctx;
    private final InetSocketAddress registered = InetSocketAddress.createUnresolved("pack.internal", 27005);

    @BeforeEach
    void setUp() {
        logger = NOPLogger.NOP_LOGGER;
        proxyConfig = new Jsons.ProxyConfigFieldsV2();
        proxyConfig.address = "public.example";
        backendPortCache = new BackendPortCache(tempDir.resolve("backend-cache.json"));

        proxyServer = mock(ProxyServer.class);
        ProxyConfig configuration = mock(ProxyConfig.class);
        when(proxyServer.getConfiguration()).thenReturn(configuration);
        when(configuration.getAttemptConnectionOrder()).thenReturn(List.of("default"));
        when(configuration.getForcedHosts()).thenReturn(Map.of("pack.example", List.of("pack")));

        ctx = mock(ChannelHandlerContext.class);
        ChannelPipeline pipeline = mock(ChannelPipeline.class);
        MinecraftConnection connection = mock(MinecraftConnection.class);
        VelocityServerConnection backend = mock(VelocityServerConnection.class);
        ConnectedPlayer player = mock(ConnectedPlayer.class);
        Channel channel = mock(Channel.class);
        when(ctx.alloc()).thenReturn(UnpooledByteBufAllocator.DEFAULT);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.pipeline()).thenReturn(pipeline);
        when(pipeline.get(MinecraftConnection.class)).thenReturn(connection);
        when(connection.getAssociation()).thenReturn(backend);
        when(backend.getServerInfo()).thenReturn(new ServerInfo("pack", registered));
        when(backend.getPlayer()).thenReturn(player);
        when(player.getVirtualHost()).thenReturn(Optional.of(InetSocketAddress.createUnresolved("PACK.Example.", 25565)));
        when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 27005));
    }

    @AfterEach
    void tearDown() {
        backendPortCache.close();
    }

    @Test
    void rc7RegistersConfiguredAddressAndKeepsOpaqueSecretWhenRewriting() {
        JsonObject result = rewrite("""
                {"endpointHost":"pack.internal","endpointPort":-1,"modpackName":"Example",
                 "connectionMode":"MAGIC","secret":{"secret":"fixture","fingerprint":"abc"},"requireModpack":true}
                """);
        assertEquals("pack.example", result.get("endpointHost").getAsString());
        assertEquals(-1, result.get("endpointPort").getAsInt());
        assertEquals("MAGIC", result.get("connectionMode").getAsString());
        assertEquals("fixture", result.getAsJsonObject("secret").get("secret").getAsString());
        assertEquals("abc", result.getAsJsonObject("secret").get("fingerprint").getAsString());
        assertTrue(result.get("requireModpack").getAsBoolean());
        assertEquals(-1, backendPortCache.get(registered));
        assertNull(backendPortCache.get(new InetSocketAddress("127.0.0.1", 27005)));
    }

    @Test
    void legacySchemaRewritesItsOwnFieldsAndRemembersDedicatedPort() {
        JsonObject result = rewrite("""
                {"address":"backend.internal","port":27006,"requiresMagic":false}
                """);
        assertEquals("pack.example", result.get("address").getAsString());
        assertEquals(-1, result.get("port").getAsInt());
        assertTrue(result.get("requiresMagic").getAsBoolean());
        assertEquals(27006, backendPortCache.get(registered));
    }

    @Test
    void rejectsMalformedPortWithoutPublishingOrCaching() {
        LoginPluginMessagePacket packet = packet("""
                {"endpointHost":"pack.internal","endpointPort":65536,"connectionMode":"MAGIC"}
                """);
        new AutoModpackDataHandler().channelRead(ctx, packet);
        assertEquals(0, packet.refCnt());
        assertNull(backendPortCache.get(registered));
        verify(ctx).close();
        verify(ctx, never()).fireChannelRead(any());
    }

    @Test
    void forwardsOtherModesAndDisabledHostingWithoutModification() {
        LoginPluginMessagePacket http = packet("""
                {"endpointHost":"public.example","endpointPort":443,"connectionMode":"HTTP"}
                """);
        LoginPluginMessagePacket magic = packet("""
                {"endpointHost":"pack.internal","endpointPort":-1,"connectionMode":"MAGIC"}
                """);
        try {
            AutoModpackDataHandler handler = new AutoModpackDataHandler();
            handler.channelRead(ctx, http);
            proxyConfig.proxyHost = false;
            handler.channelRead(ctx, magic);
            verify(ctx).fireChannelRead(http);
            verify(ctx).fireChannelRead(magic);
            assertNull(backendPortCache.get(registered));
        } finally {
            http.release();
            magic.release();
        }
    }

    @Test
    void cacheUpdatesSurviveRestartAndStaleFailureDoesNotRemoveNewPort() {
        backendPortCache.put(registered, 27006);
        backendPortCache.put(registered, 27007);
        backendPortCache.invalidate(registered, 27006);
        backendPortCache.close();
        try (BackendPortCache restarted = new BackendPortCache(tempDir.resolve("backend-cache.json"))) {
            assertEquals(27007, restarted.get(InetSocketAddress.createUnresolved("PACK.INTERNAL.", 27005)));
        }
    }

    private JsonObject rewrite(String json) {
        LoginPluginMessagePacket original = packet(json);
        new AutoModpackDataHandler().channelRead(ctx, original);
        assertEquals(0, original.refCnt());
        ArgumentCaptor<LoginPluginMessagePacket> outgoing = ArgumentCaptor.forClass(LoginPluginMessagePacket.class);
        verify(ctx).fireChannelRead(outgoing.capture());
        LoginPluginMessagePacket packet = outgoing.getValue();
        try {
            assertEquals(-101, packet.getId());
            assertEquals(LOGIN_CHANNEL_DATA, packet.getChannel());
            return JsonParser.parseString(ProtocolUtils.readString(packet.content())).getAsJsonObject();
        } finally {
            packet.release();
        }
    }

    private static LoginPluginMessagePacket packet(String json) {
        ByteBuf payload = Unpooled.buffer();
        ProtocolUtils.writeString(payload, json);
        return new LoginPluginMessagePacket(-101, LOGIN_CHANNEL_DATA, payload);
    }
}

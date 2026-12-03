package pl.skidam.automodpack_velocity.proxy.handler;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pl.skidam.automodpack_velocity.Constants;
import pl.skidam.automodpack_velocity.config.Jsons.ProxyConfigFieldsV2;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_velocity.Constants.MAGIC_AMOK;

class ProxyBackendHandlerTest {
    private ProxyConfigFieldsV2 originalConfig;

    @BeforeEach
    void configurePlugin() {
        originalConfig = Constants.proxyConfig;
        Constants.proxyConfig = new ProxyConfigFieldsV2();
    }

    @AfterEach
    void restorePluginConfig() {
        Constants.proxyConfig = originalConfig;
    }

    @Test
    void forwardsFragmentedAmokThenRelaysTlsBytesUnchanged() {
        EmbeddedChannel client = new EmbeddedChannel();
        client.config().setAutoRead(false);
        AtomicInteger retries = new AtomicInteger();
        ProxyBackendHandler handler = new ProxyBackendHandler(client, retries::incrementAndGet);
        EmbeddedChannel backend = new EmbeddedChannel(handler);
        try {
            handler.expectMagic(backend);
            ByteBuf first = Unpooled.buffer().writeShort(MAGIC_AMOK >>> 16);
            backend.writeInbound(first);
            assertEquals(0, first.refCnt());
            assertNull(client.readOutbound());
            assertFalse(client.config().isAutoRead());

            ByteBuf second = Unpooled.buffer().writeShort(MAGIC_AMOK);
            backend.writeInbound(second);
            assertEquals(0, second.refCnt());
            ByteBuf ack = client.readOutbound();
            try {
                assertEquals(MAGIC_AMOK, ack.readInt());
                assertFalse(ack.isReadable());
            } finally {
                ack.release();
            }
            assertTrue(client.config().isAutoRead());

            ByteBuf tls = Unpooled.buffer().writeInt(0x1603032A);
            backend.writeInbound(tls);
            ByteBuf received = client.readOutbound();
            try {
                assertEquals(0x1603032A, received.readInt());
            } finally {
                received.release();
            }
            assertEquals(0, tls.refCnt());
            backend.close();
            assertFalse(client.isActive());
            assertEquals(0, retries.get());
        } finally {
            backend.finishAndReleaseAll();
            client.finishAndReleaseAll();
        }
    }

    @Test
    void closesInvalidBackendAndRetriesWithoutSendingToClient() {
        EmbeddedChannel client = new EmbeddedChannel();
        AtomicInteger retries = new AtomicInteger();
        ProxyBackendHandler handler = new ProxyBackendHandler(client, retries::incrementAndGet);
        EmbeddedChannel backend = new EmbeddedChannel(handler);
        try {
            handler.expectMagic(backend);
            ByteBuf invalid = Unpooled.buffer().writeInt(0);
            backend.writeInbound(invalid);
            assertEquals(0, invalid.refCnt());
            assertFalse(backend.isActive());
            assertTrue(client.isActive());
            assertNull(client.readOutbound());
            assertEquals(1, retries.get());
        } finally {
            backend.finishAndReleaseAll();
            client.finishAndReleaseAll();
        }
    }

    @Test
    void timesOutBackendAfterIncompleteAmok() {
        EmbeddedChannel client = new EmbeddedChannel();
        AtomicInteger retries = new AtomicInteger();
        ProxyBackendHandler handler = new ProxyBackendHandler(client, retries::incrementAndGet);
        EmbeddedChannel backend = new EmbeddedChannel(handler);
        try {
            handler.expectMagic(backend);
            backend.writeInbound(Unpooled.buffer().writeByte('A'));
            backend.advanceTimeBy(5, TimeUnit.SECONDS);
            backend.runScheduledPendingTasks();
            assertFalse(backend.isActive());
            assertTrue(client.isActive());
            assertNull(client.readOutbound());
            assertEquals(1, retries.get());
        } finally {
            backend.finishAndReleaseAll();
            client.finishAndReleaseAll();
        }
    }
}

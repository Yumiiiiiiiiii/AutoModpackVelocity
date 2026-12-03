package pl.skidam.automodpack_velocity.protocol.netty.detectors;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static pl.skidam.automodpack_velocity.Constants.MAGIC_AMMH;

class AMMHDetectorTest {
    @Test
    void waitsForFragmentedMagicAndHostnameWithoutMovingReaderIndex() {
        ByteBuf frame = Unpooled.buffer();
        try {
            frame.writeByte(0);
            frame.skipBytes(1);
            frame.writeBytes(new byte[]{'A', 'M', 'M'});
            assertEquals(MatchResult.PARTIAL, AMMHDetector.check(frame));
            frame.writeByte('H');
            assertEquals(MatchResult.MATCHED, AMMHDetector.check(frame));
            frame.writeShort(3);
            frame.writeByte('a');
            assertNull(AMMHDetector.decode(frame));
            frame.writeBytes(new byte[]{'.', 'b'});
            assertEquals(new AMMHDetector.DecodeResult("a.b", 9), AMMHDetector.decode(frame));
            assertEquals(1, frame.readerIndex());
        } finally {
            frame.release();
        }
    }

    @Test
    void identifiesOrdinaryMinecraftInputWithoutConsumingIt() {
        ByteBuf frame = Unpooled.wrappedBuffer(new byte[]{0x10, 0x00});
        try {
            assertEquals(MatchResult.MISMATCH, AMMHDetector.check(frame));
            assertEquals(0, frame.readerIndex());
        } finally {
            frame.release();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"play.example.", "127.0.0.1", "::1", "[2001:db8::1]"})
    void acceptsDnsIpv4AndIpv6(String hostname) {
        byte[] host = hostname.getBytes(StandardCharsets.US_ASCII);
        ByteBuf frame = Unpooled.buffer().writeInt(MAGIC_AMMH).writeShort(host.length).writeBytes(host);
        try {
            assertEquals(new AMMHDetector.DecodeResult(hostname, host.length + 6), AMMHDetector.decode(frame));
        } finally {
            frame.release();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "host / path", "invalid:port", "host\n", "\u00e9xample.invalid"})
    void rejectsMalformedHostnames(String hostname) {
        byte[] host = hostname.getBytes(StandardCharsets.UTF_8);
        ByteBuf frame = Unpooled.buffer().writeInt(MAGIC_AMMH).writeShort(host.length).writeBytes(host);
        try {
            assertEquals(new AMMHDetector.DecodeResult(null, 0), AMMHDetector.decode(frame));
        } finally {
            frame.release();
        }
    }

    @Test
    void rejectsOversizedHostLengthImmediately() {
        ByteBuf header = Unpooled.buffer().writeInt(MAGIC_AMMH).writeShort(255);
        try {
            assertEquals(new AMMHDetector.DecodeResult(null, 0), AMMHDetector.decode(header));
        } finally {
            header.release();
        }
    }
}

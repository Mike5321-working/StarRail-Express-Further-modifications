package com.habitrain.core.game.sre.replay;

import com.habitrain.core.game.sre.replay.cold.ReplayColdProtocol;
import com.habitrain.core.game.sre.replay.cold.ReplayColdProtocolSniffer;
import com.habitrain.core.game.sre.replay.cold.ReplayColdTransferServer;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class ReplayColdPortMultiplexTest {
    @TempDir Path tempDir;

    private static final class PassthroughCapture extends ChannelInboundHandlerAdapter {
        final List<byte[]> received = new ArrayList<>();

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ByteBuf buf = (ByteBuf) msg;
            try {
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                received.add(bytes);
            } finally {
                buf.release();
            }
        }

        byte[] joined() {
            int total = received.stream().mapToInt(a -> a.length).sum();
            byte[] out = new byte[total];
            int pos = 0;
            for (byte[] chunk : received) {
                System.arraycopy(chunk, 0, out, pos, chunk.length);
                pos += chunk.length;
            }
            return out;
        }
    }

    @Test void nonHbrcProtocolsPassThroughUntouched() {
        List<byte[]> nonMatchingSamples = List.of(
                new byte[]{0x10, 0x00, 0x05, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'}, // Vanilla MC handshake
                new byte[]{(byte) 0xFE, 0x01},                                                   // Legacy ping
                "AMMH\u0000\u0001test".getBytes(StandardCharsets.US_ASCII),                      // AutoModpack AMMH
                "PROXY TCP4 127.0.0.1 127.0.0.1 12345 35400\r\n".getBytes(StandardCharsets.US_ASCII), // HAProxy
                new byte[]{0x16, 0x03, 0x01, 0x00, 0x20},                                        // TLS ClientHello
                new byte[]{(byte) 0xFF, 0x01, 0x00, 0x05, 0x06}                                  // Byte-0 0xFF but non-HBRC
        );

        for (byte[] sample : nonMatchingSamples) {
            PassthroughCapture capture = new PassthroughCapture();
            EmbeddedChannel ch = new EmbeddedChannel(
                    ReplayColdProtocolSniffer.multiplexed(() -> null, () -> null),
                    capture
            );
            try {
                ch.writeInbound(Unpooled.wrappedBuffer(sample));
                assertNull(ch.pipeline().get(ReplayColdProtocolSniffer.class), "Sniffer must remove itself on mismatch");
                assertArrayEquals(sample, capture.joined(), "Non-HBRC traffic must be forwarded verbatim");
            } finally {
                ch.finishAndReleaseAll();
            }
        }
    }

    @Test void fragmentedHbrcMagicHijacksPipelineAndStripsDownstreamHandlers() {
        var backend = new ReplayColdTransferServer.Backend() {
            @Override public ReplayColdPolicy policy() { return ReplayColdPolicy.defaults(); }
            @Override public int onlinePlayerCount() { return 0; }
            @Override public boolean isMatchActive() { return false; }
            @Override public int minecraftPort() { return 35400; }
            @Override public ReplayColdTransferServer.ColdStats coldStats() { return new ReplayColdTransferServer.ColdStats(0, 0, 0); }
            @Override public CompletableFuture<ReplayColdTransferServer.SelectedBatch> selectColdBatch(long maxBatchBytes, ZoneId zone) {
                return CompletableFuture.completedFuture(null);
            }
            @Override public CompletableFuture<Integer> deleteColdRounds(Collection<UUID> ids) { return CompletableFuture.completedFuture(0); }
            @Override public CompletableFuture<Void> unpinColdRounds(Collection<UUID> ids) { return CompletableFuture.completedFuture(null); }
            @Override public Path stagingDir() { return tempDir; }
            @Override public String serverVersion() { return "test"; }
        };

        ReplayColdTransferServer server = new ReplayColdTransferServer(backend);
        PassthroughCapture mcDownstream = new PassthroughCapture();
        EmbeddedChannel ch = new EmbeddedChannel(
                ReplayColdProtocolSniffer.multiplexed(() -> server, () -> null),
                mcDownstream
        );
        try {
            // Feed magic header 1 byte at a time
            for (byte b : ReplayColdProtocol.MAGIC) {
                ch.writeInbound(Unpooled.wrappedBuffer(new byte[]{b}));
            }
            assertNull(ch.pipeline().get(PassthroughCapture.class), "Downstream MC handlers must be stripped on HBRC match");
            assertNotNull(ch.pipeline().get("habitrain_cold_frame_decoder"));
            assertNotNull(ch.pipeline().get("habitrain_cold_session"));
            assertEquals(0, mcDownstream.joined().length);

            // Send HELLO -> since transferEnabled=false in defaults, server returns SERVICE_DISABLED error frame
            byte[] helloJson = "{\"protocol\":1,\"clientId\":\"test\",\"clientNonce\":\"nonce1234567890\"}".getBytes(StandardCharsets.UTF_8);
            ByteBuf frame = Unpooled.buffer(5 + helloJson.length);
            frame.writeByte(ReplayColdProtocol.TYPE_HELLO);
            frame.writeInt(helloJson.length);
            frame.writeBytes(helloJson);
            ch.writeInbound(frame);

            ByteBuf resp = ch.readOutbound();
            assertNotNull(resp);
            try {
                assertEquals(ReplayColdProtocol.TYPE_ERROR, resp.readUnsignedByte());
                int len = resp.readInt();
                byte[] body = new byte[len];
                resp.readBytes(body);
                assertTrue(new String(body, StandardCharsets.UTF_8).contains("SERVICE_DISABLED"));
            } finally {
                resp.release();
            }
        } finally {
            ch.finishAndReleaseAll();
            server.shutdown();
        }
    }
}

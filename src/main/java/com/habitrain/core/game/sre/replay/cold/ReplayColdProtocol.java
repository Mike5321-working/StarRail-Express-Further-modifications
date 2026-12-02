package com.habitrain.core.game.sre.replay.cold;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.CorruptedFrameException;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Wire protocol constants and binary framing codec for HBRC v1 (HabiTrain Replay Cold Transfer).
 *
 * <p>Wire framing after the 8-byte connection magic header:
 * {@code [type: uint8][length: uint32 big-endian][payload: length bytes]}.</p>
 */
public final class ReplayColdProtocol {
    public static final int PROTOCOL_VERSION = 1;

    /**
     * Collision-free 8-byte magic header: {@code FF 48 42 52 43 00 01 0A} ({@code \xFFHBRC\x00\x01\n}).
     * Byte 0 ({@code 0xFF}) immediately mismatches Vanilla MC short handshakes, Legacy Ping ({@code 0xFE}),
     * HAProxy ({@code PROXY} / v2), AutoModpack ({@code AMMH} / TLS {@code 0x16}), and HTTP.
     */
    public static final byte[] MAGIC = new byte[]{
            (byte) 0xFF, 'H', 'B', 'R', 'C', 0x00, 0x01, '\n'
    };

    public static final int TYPE_HELLO = 0x01;
    public static final int TYPE_CHALLENGE = 0x02;
    public static final int TYPE_AUTH_PROOF = 0x03;
    public static final int TYPE_AUTH_RESULT = 0x04;
    public static final int TYPE_PULL_REQUEST = 0x05;
    public static final int TYPE_PULL_META = 0x06;
    public static final int TYPE_DATA_CHUNK = 0x07;
    public static final int TYPE_DATA_END = 0x08;
    public static final int TYPE_BATCH_ACK = 0x09;
    public static final int TYPE_ACK_RESULT = 0x0A;
    public static final int TYPE_ERROR = 0x0F;

    public static final int MAX_CONTROL_FRAME_BYTES = 64 * 1024;
    public static final int DATA_CHUNK_BYTES = 64 * 1024;
    public static final int MAX_DATA_FRAME_BYTES = 256 * 1024;
    public static final int HEADER_BYTES = 5;

    private ReplayColdProtocol() {}

    public record Frame(int type, byte[] payload) {
        public String payloadUtf8() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    public static ByteBuf encodeFrame(ChannelHandlerContext ctx, int type, byte[] payload) {
        int len = payload == null ? 0 : payload.length;
        ByteBuf buf = ctx.alloc().buffer(HEADER_BYTES + len);
        buf.writeByte(type & 0xFF);
        buf.writeInt(len);
        if (len > 0) {
            buf.writeBytes(payload);
        }
        return buf;
    }

    public static ByteBuf encodeJson(ChannelHandlerContext ctx, int type, String json) {
        return encodeFrame(ctx, type, json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Stateful Netty decoder for framed HBRC v1 packets (inbound frames from client are control frames).
     */
    public static final class FrameDecoder extends ByteToMessageDecoder {
        private final int maxPayloadBytes;

        public FrameDecoder() {
            this(MAX_CONTROL_FRAME_BYTES);
        }

        public FrameDecoder(int maxPayloadBytes) {
            this.maxPayloadBytes = maxPayloadBytes;
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            if (in.readableBytes() < HEADER_BYTES) {
                return;
            }
            int readerIdx = in.readerIndex();
            int type = in.getUnsignedByte(readerIdx);
            int length = in.getInt(readerIdx + 1);
            if (length < 0 || length > maxPayloadBytes) {
                throw new CorruptedFrameException("HBRC frame length out of bounds: " + length);
            }
            if (in.readableBytes() < HEADER_BYTES + length) {
                return;
            }
            in.skipBytes(HEADER_BYTES);
            byte[] payload = new byte[length];
            if (length > 0) {
                in.readBytes(payload);
            }
            out.add(new Frame(type, payload));
        }
    }
}

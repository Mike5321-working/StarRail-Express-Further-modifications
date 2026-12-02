package com.habitrain.core.network;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * S2C 网络包：同步当前玩家的节制（Temperance）商店条目级上次基础价，
 * 使客户端商店显示价格与服务端实际扣费口径保持完全一致。
 */
public record TemperanceStateSyncPayload(Map<String, Integer> lastPrices) implements CustomPacketPayload {
    private static final int MAX_ENTRIES = 256;
    private static final int MAX_KEY_BYTES = 512;

    public static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath("habitrain_core", "temperance_state_sync");
    public static final CustomPacketPayload.Type<TemperanceStateSyncPayload> TYPE = new CustomPacketPayload.Type<>(ID);

    public TemperanceStateSyncPayload {
        if (lastPrices == null || lastPrices.isEmpty()) {
            lastPrices = Map.of();
        } else {
            Map<String, Integer> copy = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> e : lastPrices.entrySet()) {
                if (copy.size() >= MAX_ENTRIES) break;
                if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && e.getValue() >= 0) {
                    copy.put(e.getKey(), e.getValue());
                }
            }
            lastPrices = copy.isEmpty() ? Map.of() : Collections.unmodifiableMap(copy);
        }
    }

    public static final StreamCodec<ByteBuf, TemperanceStateSyncPayload> CODEC = new StreamCodec<>() {
        @Override
        public TemperanceStateSyncPayload decode(ByteBuf buf) {
            int count = buf.readInt();
            if (count < 0 || count > MAX_ENTRIES) {
                throw new DecoderException("TemperanceStateSyncPayload: invalid entry count " + count);
            }
            if (count == 0) {
                return new TemperanceStateSyncPayload(Map.of());
            }
            Map<String, Integer> map = new LinkedHashMap<>(count);
            for (int i = 0; i < count; i++) {
                int len = buf.readInt();
                if (len <= 0 || len > MAX_KEY_BYTES || len > buf.readableBytes()) {
                    throw new DecoderException("TemperanceStateSyncPayload: invalid key length " + len);
                }
                byte[] bytes = new byte[len];
                buf.readBytes(bytes);
                String key = new String(bytes, StandardCharsets.UTF_8);
                int price = buf.readInt();
                if (price < 0) {
                    throw new DecoderException("TemperanceStateSyncPayload: negative price " + price);
                }
                map.put(key, price);
            }
            return new TemperanceStateSyncPayload(map);
        }

        @Override
        public void encode(ByteBuf buf, TemperanceStateSyncPayload payload) {
            Map<String, Integer> map = payload.lastPrices();
            if (map.size() > MAX_ENTRIES) {
                throw new EncoderException("TemperanceStateSyncPayload: entry count exceeds max " + MAX_ENTRIES);
            }
            buf.writeInt(map.size());
            for (Map.Entry<String, Integer> e : map.entrySet()) {
                byte[] bytes = e.getKey().getBytes(StandardCharsets.UTF_8);
                if (bytes.length == 0 || bytes.length > MAX_KEY_BYTES) {
                    throw new EncoderException("TemperanceStateSyncPayload: invalid key byte length " + bytes.length);
                }
                buf.writeInt(bytes.length);
                buf.writeBytes(bytes);
                buf.writeInt(Math.max(0, e.getValue()));
            }
        }
    };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void register() {
        PayloadTypeRegistry.playS2C().register(TYPE, CODEC);
    }

    public static void sendToPlayer(ServerPlayer player, Map<String, Integer> lastPrices) {
        if (player == null || player.hasDisconnected()) return;
        ServerPlayNetworking.send(player, new TemperanceStateSyncPayload(lastPrices));
    }
}

package com.habitrain.core.network;

import com.habitrain.core.HabiTrainCore;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** S2C confirmation correlated to a single {@link MapVotePreviewUploadPayload} request. */
public record MapVotePreviewUploadResultPayload(long requestId, String mapId, boolean success, String message)
        implements CustomPacketPayload {

    public static final int MAX_MESSAGE_LENGTH = 256;

    public static final Type<MapVotePreviewUploadResultPayload> TYPE =
            new Type<>(HabiTrainCore.id("map_vote_preview_upload_result"));
    public static final StreamCodec<FriendlyByteBuf, MapVotePreviewUploadResultPayload> CODEC =
            StreamCodec.ofMember(MapVotePreviewUploadResultPayload::write, MapVotePreviewUploadResultPayload::new);

    public MapVotePreviewUploadResultPayload {
        mapId = mapId == null ? "" : mapId;
        message = message == null ? "" : (message.length() > MAX_MESSAGE_LENGTH
                ? message.substring(0, MAX_MESSAGE_LENGTH) : message);
    }

    private MapVotePreviewUploadResultPayload(FriendlyByteBuf buffer) {
        this(buffer.readVarLong(),
                buffer.readUtf(MapVotePreviewUploadPayload.MAX_MAP_ID_LENGTH),
                buffer.readBoolean(),
                buffer.readUtf(MAX_MESSAGE_LENGTH));
    }

    private void write(FriendlyByteBuf buffer) {
        buffer.writeVarLong(requestId);
        buffer.writeUtf(mapId, MapVotePreviewUploadPayload.MAX_MAP_ID_LENGTH);
        buffer.writeBoolean(success);
        buffer.writeUtf(message, MAX_MESSAGE_LENGTH);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void register() {
        PayloadTypeRegistry.playS2C().register(TYPE, CODEC);
    }
}

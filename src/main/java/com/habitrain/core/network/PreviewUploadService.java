package com.habitrain.core.network;

import com.habitrain.core.api.menu.MenuGateApi;
import com.habitrain.core.config.ConfigManager;
import com.habitrain.core.config.MapVoteEntry;
import com.habitrain.core.config.MapVoteProfileSettings;
import com.habitrain.core.internal.ServerFileTasks;
import com.habitrain.core.vote.MapVoteProfileStore;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Authorization and config changes stay on the server thread; PNG writes stage to a unique
 * non-live file first so any concurrent edit, permission loss, or config save failure leaves
 * the live preview path, bytes, and caches untouched.
 */
public final class PreviewUploadService {
    private PreviewUploadService() {}

    public enum CommitStatus {
        COMMITTED,
        STAGE_FAILED,
        UNAUTHORIZED_OR_CHANGED,
        CONFIG_SAVE_FAILED
    }

    public record CommitResult(CommitStatus status, String message, String committedPath) {}

    public static void enqueue(MinecraftServer server, ServerPlayer requester, MapVotePreviewUploadPayload payload) {
        var manager = ConfigManager.getInstance();
        String mapId = payload.mapId();
        long requestId = payload.requestId();
        var entry = manager.getModeMapVoteSettings().maps.get(mapId);
        if (entry == null) {
            sendResult(requester, requestId, mapId, false, "预览图上传失败：地图不在服务器配置列表中");
            return;
        }
        var io = MapVoteProfileStore.prepareUpload(requester.serverLevel(), mapId, true);
        var previousProfile = entry.profile;
        String previous = previousProfile == null ? "" : previousProfile.previewPath;
        byte[] bytes = payload.pngBytes();

        boolean queued = ServerFileTasks.submit(server,
                () -> MapVoteProfileStore.stageUploadedPreview(io, mapId, bytes),
                (staged, failure) -> {
                    ServerPlayer player = server.getPlayerList().getPlayer(requester.getUUID());
                    if (player != requester || player.hasDisconnected()) {
                        MapVoteProfileStore.discardStagedPreview(staged);
                        return;
                    }
                    if (failure != null) {
                        MapVoteProfileStore.discardStagedPreview(staged);
                        Component err = Component.translatable("message.habitrain_core.preview.failed",
                                Component.translatable("message.habitrain_core.preview.io_failed"));
                        player.sendSystemMessage(err);
                        sendResult(player, requestId, mapId, false, err.getString());
                        return;
                    }
                    boolean authorized = player.hasPermissions(2) && !MenuGateApi.isBlocked(player, server);
                    CommitResult commit = finalizeStagedUpload(
                            manager, io, mapId, entry, previousProfile, previous, authorized, staged);
                    switch (commit.status()) {
                        case STAGE_FAILED -> {
                            Component err = Component.translatable("message.habitrain_core.preview.failed",
                                    Component.literal(commit.message()));
                            player.sendSystemMessage(err);
                            sendResult(player, requestId, mapId, false, err.getString());
                        }
                        case UNAUTHORIZED_OR_CHANGED -> {
                            Component err = Component.translatable("message.habitrain_core.preview.changed");
                            player.sendSystemMessage(err);
                            sendResult(player, requestId, mapId, false, err.getString());
                        }
                        case CONFIG_SAVE_FAILED -> {
                            Component err = Component.translatable("message.habitrain_core.preview.save_failed");
                            player.sendSystemMessage(err);
                            sendResult(player, requestId, mapId, false, err.getString());
                        }
                        case COMMITTED -> {
                            player.sendSystemMessage(Component.translatable("message.habitrain_core.preview.saved", mapId));
                            List<MapVoteProfilePayload> profiles = buildAuthoritativeProfiles(
                                    io, mapId, manager.getModeMapVoteSettings().maps.get(mapId));
                            for (ServerPlayer recipient : server.getPlayerList().getPlayers()) {
                                for (var profile : profiles) {
                                    ServerPlayNetworking.send(recipient, profile);
                                }
                            }
                            sendResult(player, requestId, mapId, true, "");
                        }
                    }
                });
        if (queued) {
            requester.sendSystemMessage(Component.translatable("message.habitrain_core.preview.saving"));
        } else {
            Component busy = Component.translatable("message.habitrain_core.preview.busy");
            requester.sendSystemMessage(busy);
            sendResult(requester, requestId, mapId, false, busy.getString());
        }
    }

    /**
     * Server-thread atomic verification and commit/discard for a staged preview upload.
     * Package/public static for direct regression testing without a live MinecraftServer.
     */
    public static CommitResult finalizeStagedUpload(
            ConfigManager manager,
            MapVoteProfileStore.UploadContext io,
            String mapId,
            MapVoteEntry expectedEntry,
            MapVoteProfileSettings expectedProfile,
            String expectedPreviousPath,
            boolean authorized,
            MapVoteProfileStore.StagedPreview staged) {
        if (staged == null || !staged.success()) {
            MapVoteProfileStore.discardStagedPreview(staged);
            return new CommitResult(CommitStatus.STAGE_FAILED,
                    staged == null ? "服务器写入图片失败" : staged.message(), "");
        }
        MapVoteEntry currentEntry = manager.getModeMapVoteSettings().maps.get(mapId);
        if (!authorized
                || currentEntry != expectedEntry
                || currentEntry == null
                || currentEntry.profile != expectedProfile
                || (expectedProfile != null && !Objects.equals(expectedProfile.previewPath, expectedPreviousPath))) {
            MapVoteProfileStore.discardStagedPreview(staged);
            return new CommitResult(CommitStatus.UNAUTHORIZED_OR_CHANGED, "权限失效或地图配置已变更", "");
        }
        if (!manager.saveMapVotePreviewPath(mapId, staged.relativePath()).successful()) {
            MapVoteProfileStore.discardStagedPreview(staged);
            return new CommitResult(CommitStatus.CONFIG_SAVE_FAILED, "保存预览图配置失败", "");
        }
        MapVoteProfileStore.commitStagedPreview(io, mapId, staged, expectedPreviousPath);
        return new CommitResult(CommitStatus.COMMITTED, "", staged.relativePath());
    }

    private static List<MapVoteProfilePayload> buildAuthoritativeProfiles(
            MapVoteProfileStore.UploadContext io, String mapId, MapVoteEntry liveEntry) {
        if (liveEntry == null) return List.of();
        return MapVoteProfilePayload.fragment(MapVoteProfileStore.loadProfiles(
                io.base(), List.of(mapId), Map.of(mapId, liveEntry)));
    }

    public static void sendResult(ServerPlayer player, long requestId, String mapId, boolean success, String message) {
        if (player == null || player.hasDisconnected()) return;
        if (ServerPlayNetworking.canSend(player, MapVotePreviewUploadResultPayload.TYPE)) {
            ServerPlayNetworking.send(player, new MapVotePreviewUploadResultPayload(requestId, mapId, success, message));
        }
    }
}

package com.habitrain.core.game.sre.replay;

import com.habitrain.core.api.match.MatchStateApi;
import com.habitrain.core.api.match.replay.LastMatchReplay;
import com.habitrain.core.config.MenuGateService;
import com.habitrain.core.game.sre.replay.cold.ReplayColdTarPackager;
import com.habitrain.core.game.sre.replay.cold.ReplayColdTransferServer;
import com.habitrain.core.network.replay.ReplayArchiveData;
import com.habitrain.core.network.replay.ReplayArchivePackets;
import com.habitrain.core.network.replay.ReplayPackets;
import com.habitrain.core.network.replay.VisualPackets;
import com.habitrain.core.network.replay.VisualTape;
import com.habitrain.core.scene.block.SettlementSummaryBoard;
import com.habitrain.core.scene.replay.ReplayBoardSessionState;
import com.habitrain.core.scene.replay.ReplayMapCapture;
import com.habitrain.core.scene.server.SceneBandwidthGovernor;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import static com.habitrain.core.network.replay.ReplayArchivePackets.*;

public final class ReplayArchiveService {
    private static final Logger LOG = LoggerFactory.getLogger(ReplayArchiveService.class);
    private static final int CAPACITY = 16;
    private static final long WRITE_BUDGET_BYTES = 256L * 1024 * 1024;
    private static final long MAX_VOICE_LANE_BYTES = 96L * 1024 * 1024;
    private static final long RATE = 768 * 1024L, GLOBAL = 4L * 1024 * 1024;
    private static final int MAX_WAITING_ROUNDS = 16;
    private static final int MAX_WAITERS_PER_ROUND = 64;
    private static volatile State state;

    private ReplayArchiveService() {}

    public static void register() {
        ReplayArchivePackets.register();
        VisualPackets.register();
        ServerPlayNetworking.registerGlobalReceiver(VisualPackets.Frame.TYPE, (packet, ctx) -> MatchReplayRecorder.visualFrame(ctx.player(), packet));
        ServerPlayNetworking.registerGlobalReceiver(VisualPackets.Request.TYPE, (packet, ctx) -> {
            var current = state;
            if (current != null && current.server == ctx.server()) current.visualPage(ctx.player(), packet);
        });
        com.habitrain.core.api.match.MatchEvents.STARTED.register(level -> {
            State current = state;
            if (current != null && current.server == level.getServer()) {
                for (var player : level.players()) current.exports.started(player);
            }
        });
        ServerPlayNetworking.registerGlobalReceiver(ReplayPackets.ExportPresenceC2S.TYPE, (packet, ctx) ->
                ctx.server().execute(() -> {
                    State current = state;
                    if (current == null || current.server != ctx.server()
                            || ctx.server().getPlayerList().getPlayer(ctx.player().getUUID()) != ctx.player()) return;
                    current.exports.presence(ctx.player().getUUID(), packet.session(), packet.open());
                }));
        ServerLifecycleEvents.SERVER_STARTING.register(server -> state = new State(server));
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            // Flush any pending post-match voice tail BEFORE shutting down the archive I/O queue (Defect #14).
            MatchReplayRecorder.flushPendingBeforeStop();
            State s = state;
            if (s != null && s.server == server) {
                state = null;
                s.coldTransfer.shutdown();
                s.io.shutdown();
                try {
                    if (!s.io.awaitTermination(8, TimeUnit.SECONDS)) LOG.warn("Replay archive writes still draining");
                } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            State s = state;
            if (s != null && s.server == server) {
                s.tick();
                if (server.getTickCount() % 5 == 0) s.exports.poll(server);
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((h, server) -> {
            State s = state;
            if (s != null) {
                UUID id = h.player.getUUID();
                s.exports.disconnect(id);
                s.summaryLane.remove(id);
                s.voiceLane.remove(id);
                s.visualLane.remove(id);
                s.throttle.remove(id);
                s.lastShare.remove(id);
                s.lastExport.remove(id);
                s.lastVisual.remove(id);
                s.lastRecording.remove(id);
                s.lastColdControl.remove(id);
                s.viewed.remove(id);
                s.removeWaitingPlayer(id);
                s.bandwidth.forget(id);
            }
        });
        ServerPlayNetworking.registerGlobalReceiver(Request.TYPE, (request, ctx) -> ctx.server().execute(() -> {
            if (state != null && state.server == ctx.server()) state.receive(ctx.player(), request);
        }));
        ServerPlayNetworking.registerGlobalReceiver(ReplayPackets.RequestVoiceExportC2S.TYPE, (request, ctx) -> ctx.server().execute(() -> {
            if (state != null && state.server == ctx.server()) state.exportAccess(ctx.player(), request.roundId());
        }));
        ServerPlayNetworking.registerGlobalReceiver(SetVoiceRecording.TYPE, (request, ctx) -> ctx.server().execute(() -> {
            if (state != null && state.server == ctx.server()) state.setVoiceRecording(ctx.player(), request.enabled());
        }));
        ServerPlayNetworking.registerGlobalReceiver(CheckedLimit.TYPE, (request, ctx) -> ctx.server().execute(() -> {
            if (state != null && state.server == ctx.server() && ReplayArchive.validLimit(request.expected())) {
                state.receive(ctx.player(), Request.settings(LIMIT, request.limit()), request.expected());
            }
        }));
        ServerPlayNetworking.registerGlobalReceiver(ColdArchiveConfigUpdateC2S.TYPE, (request, ctx) -> ctx.server().execute(() -> {
            if (state != null && state.server == ctx.server()) state.updateColdConfig(ctx.player(), request);
        }));
        ServerPlayNetworking.registerGlobalReceiver(ColdArchiveActionC2S.TYPE, (request, ctx) -> ctx.server().execute(() -> {
            if (state != null && state.server == ctx.server()) state.handleColdAction(ctx.player(), request);
        }));
        ServerPlayNetworking.registerGlobalReceiver(ReplayPackets.ShareSessionC2S.TYPE, (request, ctx) -> ctx.server().execute(() -> {
            if (state != null && state.server == ctx.server()) state.receiveShareSession(ctx.player(), request);
        }));
    }

    /** Handles seamless stateful handoff from backpack history preview to a nearby lobby replay table. */
    public static void shareSession(ServerPlayer player, ReplayPackets.ShareSessionC2S packet) {
        State s = state;
        if (s != null && s.server == player.getServer()) {
            s.receiveShareSession(player, packet);
        }
    }

    public static String describeColdStatusForCommand(MinecraftServer server) {
        State s = state;
        if (s == null || s.server != server) {
            return "§c回放归档服务尚未初始化";
        }
        ReplayColdPolicy p = s.coldPolicy;
        ReplayColdTransferServer.RuntimeTelemetry t = s.coldTransfer.telemetry();
        String hotInfo = String.format(Locale.ROOT, "%.2f / %.2f GiB (%d 场)",
                s.cachedHotUsed / (double) ReplayArchive.GIB,
                s.cachedHotLimit / (double) ReplayArchive.GIB,
                s.cachedHotRoundCount);
        String coldInfo = String.format(Locale.ROOT, "%.2f / %.2f GiB (%d 场)",
                s.cachedColdUsed / (double) ReplayArchive.GIB,
                s.cachedColdLimit / (double) ReplayArchive.GIB,
                s.cachedColdRoundCount);
        String portDesc = p.multiplexMinecraftPort()
                ? "复用 MC 端口 (" + t.effectivePort() + ")"
                : "独立端口 (" + t.effectivePort() + (t.standaloneListening() ? " §a监听中" : " §c未监听") + "§7)";
        String winDesc = p.scheduleEnabled()
                ? ReplayColdPolicy.formatMinuteOfDay(p.windowStartMinute()) + "-" + ReplayColdPolicy.formatMinuteOfDay(p.windowEndMinute())
                        + " (" + p.resolvedZone().getId() + ")"
                : "不限时间";
        return "§6=== 回放冷热分层归档状态 ===\n"
                + "§7热数据: §f" + hotInfo + "\n"
                + "§7冷数据: §b" + coldInfo + "\n"
                + "§7远端传输: " + (p.transferEnabled() ? "§a已启用" : "§c未启用")
                + " §7| 密码: " + (p.hasPassword() ? "§a已设置" : "§c未设置") + "\n"
                + "§7端口模式: §f" + portDesc + "\n"
                + "§7传输窗口: §f" + winDesc + " §7| 最大在线人数: §f" + p.maxOnlinePlayers()
                + " §7| 对局暂停: " + (p.pauseDuringActiveMatch() ? "§a开" : "§7关") + "\n"
                + "§7当前门控: §e" + t.gateState().name()
                + (t.manualPassRemainingSec() > 0 ? " §a(单次放行剩余 " + t.manualPassRemainingSec() + "s)" : "") + "\n"
                + "§7累计归档: §f" + t.totalTransferredRounds() + " 场 ("
                + String.format(Locale.ROOT, "%.2f MiB", t.totalTransferredBytes() / (double) ReplayColdPolicy.MIB) + ")"
                + (t.lastError().isEmpty() ? "" : "\n§c最近错误: " + t.lastError());
    }

    public static CompletableFuture<Boolean> setColdPasswordFromCommand(MinecraftServer server, String password) {
        State s = state;
        if (s == null || s.server != server || password == null || password.isEmpty()
                || password.length() > ReplayColdPolicy.MAX_PASSWORD_LENGTH) {
            return CompletableFuture.completedFuture(false);
        }
        return s.applyColdPolicyFromCommand(policy -> policy.withNewPassword(password));
    }

    public static CompletableFuture<Boolean> setColdTransferEnabledFromCommand(MinecraftServer server, boolean enabled) {
        State s = state;
        if (s == null || s.server != server) {
            return CompletableFuture.completedFuture(false);
        }
        return s.applyColdPolicyFromCommand(policy -> policy.withTransferEnabled(enabled));
    }

    public static boolean setColdManualPassFromCommand(MinecraftServer server, boolean grant) {
        State s = state;
        if (s == null || s.server != server) return false;
        if (grant) s.coldTransfer.grantManualPass();
        else s.coldTransfer.revokeManualPass();
        return true;
    }

    static boolean shouldRecordVoice(MinecraftServer server) {
        State active = state;
        return active != null && active.server == server && active.voicePolicyReady && active.recordVoice;
    }

    static boolean canExportVoice(LastMatchReplay replay, UUID player, boolean admin) {
        return admin || replay.participants().stream().anyMatch(participant -> participant.id().equals(player));
    }

    /** Cancels any active preparing barrier when a shared board is explicitly ended to idle. */
    static void cancelPreparing(SettlementSummaryBoard.Marker marker) {
        State s = state;
        if (s != null) {
            s.cancelPreparing(marker);
        }
    }

    /** Returns cached duration ticks for a recently viewed or shared archived round, or -1 if unknown. */
    static int cachedDuration(UUID roundId) {
        State s = state;
        if (s == null || roundId == null) return -1;
        Integer dur = s.durationCache.get(roundId);
        return dur == null ? -1 : dur;
    }

    /** Checks whether any loaded replay table near {@code player} is currently actively playing {@code roundId}. */
    static boolean isNearActiveBoardPlaying(ServerPlayer player, UUID roundId) {
        if (player == null || roundId == null || player.isSpectator()) return false;
        ServerLevel level = player.serverLevel();
        State s = state;
        if (s != null) {
            for (var prep : s.preparing.values()) {
                if (prep.level == level && prep.round.equals(roundId) && State.near(player, level, prep.marker.getBlockPos())) {
                    return true;
                }
            }
            for (var entry : s.activeSharedBoards.entrySet()) {
                BlockPos pos = entry.getKey();
                if (roundId.equals(entry.getValue()) && State.near(player, level, pos)) {
                    var be = level.getBlockEntity(pos);
                    if (be instanceof SettlementSummaryBoard.Marker m && m.session() != null
                            && m.session().active() && m.session().roundId().equals(roundId)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static void onRoundReady(MinecraftServer owner, UUID roundId) {
        State s = state;
        if (s != null && s.server == owner && roundId != null) {
            s.notifyWaitingForRound(roundId);
        }
    }

    static boolean saveWithQuotaFallback(ReplayArchive archive, UUID roundId, long finishedAt, String mapHash,
                                         byte[] summary, List<byte[]> patches, byte[] voice,
                                         Map<UUID, byte[]> compressedVisuals) throws IOException {
        if (archive.save(roundId, finishedAt, mapHash, summary, patches, voice, compressedVisuals)) {
            return true;
        }
        if (!compressedVisuals.isEmpty()) {
            LOG.warn("Replay {} with visual streams did not fit archive quota; retrying without visual streams", roundId);
            if (archive.save(roundId, finishedAt, mapHash, summary, patches, voice, Map.of())) {
                return true;
            }
        }
        if (voice != null && voice.length > 0) {
            LOG.warn("Replay {} with voice did not fit archive quota; retrying without voice", roundId);
            return archive.save(roundId, finishedAt, mapHash, summary, patches, new byte[0], Map.of());
        }
        return false;
    }

    static CompletableFuture<Void> archive(MinecraftServer owner, ReplayPackets.LastMatchSummaryS2C data,
                                           ReplayMapCapture.Result map, long finishedAt, byte[] voice, VisualTape.Builder visuals) {
        State s = state;
        if (s == null || s.server != owner) return CompletableFuture.failedFuture(new IOException("Replay archive is closed"));
        UUID roundId = data.replay().roundId();
        s.rememberDuration(roundId, data.replay().durationTicks());
        s.archivingRounds.add(roundId);
        CompletableFuture<Void> write = s.io.submitSettlement(map.bytes() + ReplayPackets.MAX_SUMMARY + (long) voice.length + visuals.size(), () -> {
            if (s.archive == null) s.tryOpenArchiveOnIoThread();
            if (s.archive == null) throw new IOException(s.lockBusy
                    ? "A previous replay archive writer is still draining" : "Replay archive initialization failed");
            Map<UUID, byte[]> compressedVisuals = visuals.compress(data.replay().participants().stream()
                    .map(LastMatchReplay.Participant::id).collect(java.util.stream.Collectors.toSet()));
            if (!saveWithQuotaFallback(s.archive, roundId, finishedAt, map.manifest().hash(),
                    ReplayArchiveData.encode(data), map.patches(), voice, compressedVisuals)) {
                throw new IOException("Replay does not fit the archive quota");
            }
            s.refreshArchiveSnapshot(s.archive);
            return null;
        });
        write.whenComplete((ignored, failure) -> {
            s.archivingRounds.remove(roundId);
            if (failure == null) {
                owner.execute(() -> {
                    if (state == s) s.notifyWaitingForRound(roundId);
                });
            }
        });
        return write;
    }

    /**
     * Pure, Minecraft-free per-action throttle separating LOOKUP / SECTIONS / VOICE (50 ms)
     * from admin control actions (200 ms), so immediate SECTIONS / VOICE follow-ups after a
     * Summary are never silently dropped (Defect #14 fix).
     */
    static final class RequestThrottle {
        static final long FAST_INTERVAL_NANOS = 50_000_000L;
        static final long CONTROL_INTERVAL_NANOS = 200_000_000L;

        private final Map<UUID, Long> lastLookup = new HashMap<>();
        private final Map<UUID, Long> lastSections = new HashMap<>();
        private final Map<UUID, Long> lastVoice = new HashMap<>();
        private final Map<UUID, Long> lastStats = new HashMap<>();
        private final Map<UUID, Long> lastLimit = new HashMap<>();

        boolean allow(int action, UUID player, long nowNanos) {
            Map<UUID, Long> bucket = switch (action) {
                case LOOKUP -> lastLookup;
                case SECTIONS -> lastSections;
                case VOICE -> lastVoice;
                case STATS -> lastStats;
                case LIMIT -> lastLimit;
                default -> null;
            };
            if (bucket == null) return true;
            long minInterval = (action == LOOKUP || action == SECTIONS || action == VOICE)
                    ? FAST_INTERVAL_NANOS : CONTROL_INTERVAL_NANOS;
            Long previous = bucket.get(player);
            if (previous != null && nowNanos - previous < minInterval) return false;
            bucket.put(player, nowNanos);
            return true;
        }

        void remove(UUID player) {
            lastLookup.remove(player);
            lastSections.remove(player);
            lastVoice.remove(player);
            lastStats.remove(player);
            lastLimit.remove(player);
        }
    }

    /**
     * Pure, Minecraft-free transfer lane state machine backing summary/section and voice streams.
     * Each {@link #begin(UUID)} issues a strictly monotonic epoch that supersedes any in-flight
     * async fetch or partially drained stream for that player without affecting other lanes (Defect #14).
     */
    static final class TransferLane<T> {
        private record Waiting(Request request, LongConsumer start) {}

        private static final class Slot<T> {
            @Nullable Request request;
            final long epoch;
            @Nullable Iterator<T> packets;
            @Nullable T next;
            final ArrayList<T> batch = new ArrayList<>();
            long readyAtNanos;
            long reservedBytes;
            boolean privileged;

            Slot(long epoch) {
                this.epoch = epoch;
            }

            void clearPayload() {
                if (packets instanceof ReleasableIterator releasable) {
                    releasable.release();
                }
                packets = null;
                next = null;
                batch.clear();
                privileged = false;
            }
        }

        private final int capacity;
        private final long maxTotalBytes;
        private final Map<UUID, Slot<T>> slots = new LinkedHashMap<>();
        private final LinkedHashMap<UUID, Waiting> waiting = new LinkedHashMap<>();
        private long nextEpoch;
        private long totalBytes;

        TransferLane(int capacity) {
            this(capacity, Long.MAX_VALUE);
        }

        TransferLane(int capacity, long maxTotalBytes) {
            this.capacity = Math.max(1, capacity);
            this.maxTotalBytes = maxTotalBytes <= 0L ? Long.MAX_VALUE : maxTotalBytes;
        }

        private void releaseSlot(Slot<T> slot) {
            if (slot == null) return;
            totalBytes = Math.max(0L, totalBytes - slot.reservedBytes);
            slot.reservedBytes = 0L;
            slot.clearPayload();
        }

        /**
         * Starts or supersedes a transfer for {@code player}.
         * Returns a positive monotonic epoch, or {@code -1L} when full for a new player.
         */
        long begin(UUID player) {
            if (!slots.containsKey(player) && slots.size() >= capacity) return -1L;
            long epoch = ++nextEpoch;
            Slot<T> prev = slots.put(player, new Slot<>(epoch));
            releaseSlot(prev);
            return epoch;
        }

        boolean startOrQueue(UUID player, Request request, LongConsumer start) {
            Slot<T> active = slots.get(player);
            if (active != null && request.equals(active.request)) return false;
            if (active == null && (slots.size() >= capacity || !waiting.isEmpty())) {
                if (waiting.size() >= 64 && !waiting.containsKey(player)) return false;
                waiting.put(player, new Waiting(request, start));
                return false;
            }
            startRead(player, request, start);
            return true;
        }

        private void startRead(UUID player, Request request, LongConsumer start) {
            long epoch = begin(player);
            slots.get(player).request = request;
            start.accept(epoch);
        }

        void admitWaiting() {
            while (slots.size() < capacity && !waiting.isEmpty()) {
                var entry = waiting.pollFirstEntry();
                startRead(entry.getKey(), entry.getValue().request(), entry.getValue().start());
            }
        }

        /**
         * Installs fetched packets only if {@code epoch} is still current and still awaiting I/O.
         * Returns {@code false} (dropping stale async results) if superseded, cancelled, or over byte budget.
         */
        boolean installIfCurrent(UUID player, long epoch, Iterator<T> packets) {
            return installIfCurrent(player, epoch, packets, 0L, false);
        }

        boolean installIfCurrent(UUID player, long epoch, Iterator<T> packets, long bytes) {
            return installIfCurrent(player, epoch, packets, bytes, false);
        }

        boolean installIfCurrent(UUID player, long epoch, Iterator<T> packets, long bytes, boolean privileged) {
            Slot<T> slot = slots.get(player);
            if (slot == null || slot.epoch != epoch || slot.packets != null) {
                if (packets instanceof ReleasableIterator releasable) releasable.release();
                return false;
            }
            if (packets == null || !packets.hasNext()) {
                releaseSlot(slots.remove(player));
                return true;
            }
            long clampedBytes = Math.max(0L, bytes);
            if (clampedBytes > 0L && totalBytes > maxTotalBytes - clampedBytes) {
                releaseSlot(slots.remove(player));
                if (packets instanceof ReleasableIterator releasable) releasable.release();
                return false;
            }
            slot.packets = packets;
            slot.reservedBytes = clampedBytes;
            slot.privileged = privileged;
            totalBytes += clampedBytes;
            return true;
        }

        boolean isCurrent(UUID player, long epoch) {
            Slot<T> slot = slots.get(player);
            return slot != null && slot.epoch == epoch;
        }

        boolean cancelIfCurrent(UUID player, long epoch) {
            Slot<T> slot = slots.get(player);
            if (slot == null || slot.epoch != epoch) return false;
            releaseSlot(slots.remove(player));
            return true;
        }

        boolean hasActive(UUID player) {
            return slots.containsKey(player);
        }

        boolean isLookupFor(UUID player, UUID round) {
            Slot<T> slot = slots.get(player);
            return slot != null && slot.request != null
                    && slot.request.action() == LOOKUP && round.equals(slot.request.round());
        }

        boolean hasReady(UUID player) {
            Slot<T> slot = slots.get(player);
            return slot != null && slot.packets != null;
        }

        int size() {
            return slots.size();
        }

        void remove(UUID player) {
            waiting.remove(player);
            releaseSlot(slots.remove(player));
        }

        /**
         * Drains the next ready item for {@code player} without bandwidth pacing (useful for unit tests).
         * Returns {@code null} if idle or still awaiting async I/O; clears the slot when exhausted.
         */
        @Nullable
        T poll(UUID player) {
            Slot<T> slot = slots.get(player);
            if (slot == null || slot.packets == null) return null;
            T out;
            if (!slot.batch.isEmpty()) {
                out = slot.batch.removeFirst();
                if (slot.batch.isEmpty()) slot.readyAtNanos = 0L;
            } else if (slot.next != null) {
                out = slot.next;
                slot.next = null;
            } else if (slot.packets.hasNext()) {
                out = slot.packets.next();
            } else {
                releaseSlot(slots.remove(player));
                return null;
            }
            if (slot.batch.isEmpty() && slot.next == null && !slot.packets.hasNext()) {
                releaseSlot(slots.remove(player));
            }
            return out;
        }

        void drain(Predicate<UUID> alive,
                   Predicate<UUID> defer,
                   ToIntFunction<T> byteEstimator,
                   Predicate<T> sectionPacket,
                   SceneBandwidthGovernor bandwidth,
                   long rateBytesPerSec,
                   BiConsumer<UUID, T> sender) {
            drain(alive, defer, id -> true, byteEstimator, sectionPacket, bandwidth, rateBytesPerSec, sender, null);
        }

        void drain(Predicate<UUID> alive,
                   Predicate<UUID> defer,
                   Predicate<UUID> canDeliverPrivileged,
                   ToIntFunction<T> byteEstimator,
                   Predicate<T> sectionPacket,
                   SceneBandwidthGovernor bandwidth,
                   long rateBytesPerSec,
                   BiConsumer<UUID, T> sender,
                   @Nullable BiConsumer<UUID, @Nullable Request> onPrivilegeRevoked) {
            List<Map.Entry<UUID, @Nullable Request>> revoked = null;
            var iterator = slots.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                UUID id = entry.getKey();
                Slot<T> slot = entry.getValue();
                if (!alive.test(id)) {
                    releaseSlot(slot);
                    iterator.remove();
                    continue;
                }
                if (slot.packets == null) continue;
                if (slot.privileged && !canDeliverPrivileged.test(id)) {
                    Request req = slot.request;
                    releaseSlot(slot);
                    iterator.remove();
                    if (onPrivilegeRevoked != null) {
                        if (revoked == null) revoked = new ArrayList<>();
                        revoked.add(new AbstractMap.SimpleImmutableEntry<>(id, req));
                    }
                    continue;
                }
                if (defer.test(id)) continue;
                if (slot.batch.isEmpty()) {
                    if (slot.next == null && !slot.packets.hasNext()) {
                        releaseSlot(slot);
                        iterator.remove();
                        continue;
                    }
                    T first = slot.next == null ? slot.packets.next() : slot.next;
                    slot.next = null;
                    slot.batch.add(first);
                    int bytes = byteEstimator.applyAsInt(first);
                    if (sectionPacket.test(first)) {
                        while (slot.batch.size() < ReplayPackets.SECTION_BATCH_FRAGMENTS && slot.packets.hasNext()) {
                            T next = slot.packets.next();
                            int size = byteEstimator.applyAsInt(next);
                            if (bytes + size > ReplayPackets.SECTION_BATCH_BYTES || !sectionPacket.test(next)) {
                                slot.next = next;
                                break;
                            }
                            bytes += size;
                            slot.batch.add(next);
                        }
                    }
                    slot.readyAtNanos = bandwidth.reserve(id, bytes, rateBytesPerSec);
                }
                if (bandwidth.nowNanos() - slot.readyAtNanos < 0) continue;
                if (slot.privileged && !canDeliverPrivileged.test(id)) {
                    Request req = slot.request;
                    releaseSlot(slot);
                    iterator.remove();
                    if (onPrivilegeRevoked != null) {
                        if (revoked == null) revoked = new ArrayList<>();
                        revoked.add(new AbstractMap.SimpleImmutableEntry<>(id, req));
                    }
                    continue;
                }
                for (T packet : slot.batch) sender.accept(id, packet);
                slot.batch.clear();
                if (slot.next == null && !slot.packets.hasNext()) {
                    releaseSlot(slot);
                    iterator.remove();
                }
            }
            if (revoked != null && onPrivilegeRevoked != null) {
                for (var item : revoked) {
                    onPrivilegeRevoked.accept(item.getKey(), item.getValue());
                }
            }
        }
    }

    private interface ReleasableIterator {
        void release();
    }

    /** Lazy chunk slicer for archive voice payloads — avoids pre-allocating thousands of packet objects and copies. */
    private static final class VoiceChunkIterator implements Iterator<CustomPacketPayload>, ReleasableIterator {
        private final UUID round;
        private byte @Nullable [] voice;
        private int offset;

        VoiceChunkIterator(UUID round, byte[] voice) {
            this.round = round;
            this.voice = voice;
        }

        @Override
        public boolean hasNext() {
            return voice != null && offset < voice.length;
        }

        @Override
        public CustomPacketPayload next() {
            byte[] data = voice;
            if (data == null || offset >= data.length) throw new NoSuchElementException();
            int start = offset;
            int end = Math.min(data.length, start + ReplayPackets.FRAGMENT_BYTES);
            offset = end;
            byte[] slice = Arrays.copyOfRange(data, start, end);
            if (offset >= data.length) voice = null;
            return new Voice(new ReplayPackets.ReplayVoiceChunkS2C(round, start, data.length, slice));
        }

        @Override
        public void release() {
            voice = null;
        }
    }

    /** Lazy chunk slicer for archive section patches — drops each section byte[] as soon as it finishes streaming. */
    private static final class SectionChunkIterator implements Iterator<CustomPacketPayload>, ReleasableIterator {
        private final UUID round;
        private final Iterator<Map.Entry<Integer, byte[]>> sections;
        private int currentIndex;
        private byte @Nullable [] currentData;
        private int offset;

        SectionChunkIterator(UUID round, Map<Integer, byte[]> patches) {
            this.round = round;
            this.sections = patches.entrySet().iterator();
            advance();
        }

        private void advance() {
            currentData = null;
            offset = 0;
            while (sections.hasNext()) {
                var next = sections.next();
                byte[] data = next.getValue();
                if (data != null && data.length > 0) {
                    currentIndex = next.getKey();
                    currentData = data;
                    return;
                }
            }
        }

        @Override
        public boolean hasNext() {
            return currentData != null;
        }

        @Override
        public CustomPacketPayload next() {
            byte[] data = currentData;
            if (data == null) throw new NoSuchElementException();
            int idx = currentIndex;
            int start = offset;
            int end = Math.min(data.length, start + ReplayPackets.FRAGMENT_BYTES);
            offset = end;
            byte[] slice = Arrays.copyOfRange(data, start, end);
            if (offset >= data.length) advance();
            return new Section(new ReplayPackets.ReplaySectionPatchS2C(round, idx, start, data.length, slice));
        }

        @Override
        public void release() {
            currentData = null;
        }
    }

    record FetchedStream(Iterator<CustomPacketPayload> packets, long estimatedBytes) {
        static FetchedStream ofSingle(CustomPacketPayload payload) {
            return new FetchedStream(List.of(payload).iterator(), 0L);
        }
    }

    record ResolvedStream(FetchedStream stream, boolean registerWaiting) {}

    private static FetchedStream voiceStream(UUID round, byte[] voice) {
        if (voice.length == 0) {
            return FetchedStream.ofSingle(new Voice(new ReplayPackets.ReplayVoiceChunkS2C(round, 0, 0, new byte[0])));
        }
        return new FetchedStream(new VoiceChunkIterator(round, voice), voice.length);
    }

    private static FetchedStream sectionStream(UUID round, Map<Integer, byte[]> patches) {
        long total = 0L;
        for (byte[] data : patches.values()) {
            if (data != null) total += data.length;
        }
        return new FetchedStream(new SectionChunkIterator(round, patches), total);
    }

    static ResolvedStream resolveArchiveRequest(
            Request r,
            UUID requesterId,
            boolean isAdmin,
            @Nullable ReplayArchive archive,
            @Nullable ReplayBoardService.LatestFallback latest,
            boolean archiveOpening,
            boolean roundInFlight,
            @Nullable BiConsumer<UUID, Integer> onDuration) throws Exception {
        UUID round = r.round();
        ReplayBoardService.LatestFallback matchingLatest = latest != null
                && round.equals(latest.packet().replay().roundId()) ? latest : null;

        if (r.action() == VOICE) {
            if (archive != null) {
                ReplayPackets.LastMatchSummaryS2C summary = null;
                boolean presentInArchive = true;
                if (!isAdmin) {
                    byte[] rawSum = archive.summary(round);
                    if (rawSum == null) {
                        presentInArchive = false;
                    } else {
                        summary = ReplayArchiveData.decode(rawSum);
                        if (onDuration != null) onDuration.accept(round, summary.replay().durationTicks());
                        if (!canExportVoice(summary.replay(), requesterId, false)) {
                            return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, ERROR)), false);
                        }
                    }
                }
                if (presentInArchive) {
                    byte[] voice = archive.voice(round);
                    if (voice != null) {
                        if (summary != null) voice = ReplayVoiceDelivery.forRecipient(summary, voice, requesterId, false);
                        return new ResolvedStream(voiceStream(round, voice), false);
                    }
                }
            }
            if (matchingLatest != null) {
                ReplayPackets.LastMatchSummaryS2C latestPacket = matchingLatest.packet();
                if (onDuration != null) onDuration.accept(round, latestPacket.replay().durationTicks());
                if (!isAdmin && !canExportVoice(latestPacket.replay(), requesterId, false)) {
                    return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, ERROR)), false);
                }
                byte[] voice = matchingLatest.voice();
                if (voice == null) voice = new byte[0];
                if (!isAdmin) voice = ReplayVoiceDelivery.forRecipient(latestPacket, voice, requesterId, false);
                return new ResolvedStream(voiceStream(round, voice), false);
            }
            if (archiveOpening || roundInFlight) {
                return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, TRANSFER_BUSY)), false);
            }
            return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, archive == null ? ERROR : MISSING)), false);
        }

        if (r.action() == SECTIONS) {
            if (archive != null) {
                var patches = archive.sections(round, r.missing());
                if (patches != null) {
                    return new ResolvedStream(sectionStream(round, patches), false);
                }
            }
            if (matchingLatest != null) {
                if (matchingLatest.map() != null) {
                    var patches = matchingLatest.sections(r.missing());
                    if (patches == null) {
                        return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, ERROR)), false);
                    }
                    return new ResolvedStream(sectionStream(round, patches), false);
                }
                if (roundInFlight) {
                    return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, TRANSFER_BUSY)), false);
                }
            }
            if (archiveOpening || roundInFlight) {
                return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, TRANSFER_BUSY)), false);
            }
            return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, archive == null ? ERROR : MISSING)), false);
        }

        boolean isShare = r.action() == SHARE;
        if (archive != null) {
            var cached = archive.boardSummary(round);
            if (cached != null) {
                var data = cached.packet();
                if (!round.equals(data.replay().roundId()) || data.replay().manifest() == null) {
                    return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, isShare ? SHARE_ERROR : ERROR)), false);
                }
                if (onDuration != null) onDuration.accept(round, data.replay().durationTicks());
                if (r.action() == LOOKUP && !r.digest().isEmpty() && r.digest().equals(cached.digest())) {
                    return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, CACHED)), false);
                }
                return new ResolvedStream(FetchedStream.ofSingle(new Summary(data)), false);
            }
        }
        if (matchingLatest != null) {
            var data = matchingLatest.packet();
            if (matchingLatest.map() != null && data.replay().manifest() != null) {
                if (onDuration != null) onDuration.accept(round, data.replay().durationTicks());
                if (r.action() == LOOKUP && !r.digest().isEmpty() && r.digest().equals(matchingLatest.digest())) {
                    return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, CACHED)), false);
                }
                return new ResolvedStream(FetchedStream.ofSingle(new Summary(data)), false);
            }
            if (roundInFlight) {
                return new ResolvedStream(
                        FetchedStream.ofSingle(new Reply(round, isShare ? SHARE_ERROR : TRANSFER_BUSY)),
                        r.action() == LOOKUP);
            }
        }
        if (archiveOpening || roundInFlight) {
            return new ResolvedStream(
                    FetchedStream.ofSingle(new Reply(round, isShare ? SHARE_ERROR : TRANSFER_BUSY)),
                    r.action() == LOOKUP);
        }
        int status = archive == null ? (isShare ? SHARE_ERROR : ERROR) : MISSING;
        return new ResolvedStream(FetchedStream.ofSingle(new Reply(round, status)), false);
    }

    private record ShareParams(double currentTick, float speed, boolean paused,
                               @Nullable UUID followPlayerUuid, boolean killCloseupEnabled, boolean roofCutaway) {
        static final ShareParams DEFAULT = new ShareParams(0.0, ReplayBoardSessionState.DEFAULT_SPEED, false, null, false, true);
    }

    private record Preparing(ServerLevel level, SettlementSummaryBoard.Marker marker, UUID round,
                             int durationTicks, ShareParams params, long deadline, Set<UUID> waiting) {}

    private static final class State {
        final ExportMatchSessions exports = new ExportMatchSessions();
        final MinecraftServer server;
        final ReplayArchiveQueue io;
        final Path root;
        final TransferLane<CustomPacketPayload> summaryLane = new TransferLane<>(CAPACITY);
        final TransferLane<CustomPacketPayload> voiceLane = new TransferLane<>(CAPACITY / 2, MAX_VOICE_LANE_BYTES);
        final RequestThrottle throttle = new RequestThrottle();
        final Map<SettlementSummaryBoard.Marker, Preparing> preparing = new HashMap<>();
        final Map<BlockPos, UUID> activeSharedBoards = new ConcurrentHashMap<>();
        final Map<UUID, Integer> durationCache = new ConcurrentHashMap<>();
        final Set<UUID> sharing = new HashSet<>();
        final Map<UUID, Long> lastShare = new HashMap<>();
        final Map<UUID, Long> lastVisual = new HashMap<>();
        final TransferLane<CustomPacketPayload> visualLane = new TransferLane<>(CAPACITY);

        void visualPage(ServerPlayer player, VisualPackets.Request request) {
            UUID id = player.getUUID(); long now = System.nanoTime();
            if (!online(player) || !ServerPlayNetworking.canSend(player, VisualPackets.Page.TYPE) || request.offset() < 0 || request.offset() > VisualTape.MAX_STREAM + VisualTape.PAGE || request.offset() % VisualTape.PAGE != 0 || now - lastVisual.getOrDefault(id, now - 1000000000L) < 50000000L || visualLane.hasActive(id)) return;
            long epoch=visualLane.begin(id);
            if (epoch<0) return;
            lastVisual.put(id, now);
            submit(() -> {
                VisualPackets.Page page;
                try { page = archive == null ? null : archive.visualPage(request); }
                catch (IOException failure) { LOG.warn("Unreadable replay visual stream {}", request.round(), failure); page = null; }
                var result = page == null ? new VisualPackets.Page(request.round(), request.subject(), request.offset(), -2, new byte[0]) : page;
                server.execute(() -> { if (online(player)) visualLane.installIfCurrent(id,epoch,List.<CustomPacketPayload>of(result).iterator()); else visualLane.cancelIfCurrent(id,epoch); });
            }, () -> server.execute(() -> visualLane.cancelIfCurrent(id,epoch)));
        }
        final Map<UUID, Long> lastExport = new HashMap<>(), lastRecording = new HashMap<>(), lastColdControl = new HashMap<>();
        final Map<UUID, LinkedHashSet<UUID>> viewed = new HashMap<>();
        final Set<UUID> archivingRounds = ConcurrentHashMap.newKeySet();
        final Map<UUID, Set<UUID>> waitingLookup = new HashMap<>();
        final SceneBandwidthGovernor bandwidth = new SceneBandwidthGovernor(System::nanoTime, GLOBAL);
        final ReplayColdTransferServer coldTransfer;
        volatile ReplayArchive archive;
        ReplayArchiveOwnership ownership;
        volatile boolean lockBusy;
        volatile boolean openPending;
        volatile long nextOpenTick;
        volatile int retryDelayTicks = 20;
        volatile boolean recordVoice;
        volatile boolean voicePolicyReady;
        volatile ReplayColdPolicy coldPolicy;
        volatile long cachedHotUsed, cachedHotLimit = ReplayArchive.DEFAULT_LIMIT;
        volatile int cachedHotRoundCount;
        volatile long cachedColdUsed, cachedColdLimit = ReplayColdPolicy.DEFAULT_COLD_LIMIT;
        volatile int cachedColdRoundCount;
        volatile int cachedOnlinePlayers;
        volatile boolean cachedMatchActive;

        State(MinecraftServer server) {
            this.server = server;
            root = server.getWorldPath(LevelResource.ROOT).resolve("habitrain").resolve("replay-archive");
            recordVoice = readVoicePolicy(root);
            coldPolicy = ReplayColdPolicy.load(root);
            cachedColdLimit = coldPolicy.coldLimitBytes();
            voicePolicyReady = true;
            io = new ReplayArchiveQueue(32, WRITE_BUDGET_BYTES, this::releaseOwnership);
            coldTransfer = new ReplayColdTransferServer(new ColdBackend());
            ReplayColdTransferServer.installActive(coldTransfer, server);
            coldTransfer.reconcileListener();
            openArchive();
        }

        void refreshArchiveSnapshot(@Nullable ReplayArchive a) {
            if (a == null) return;
            cachedHotUsed = a.used();
            cachedHotLimit = a.limit();
            cachedHotRoundCount = a.roundCount();
            cachedColdUsed = a.coldUsed();
            cachedColdLimit = a.coldLimit();
            cachedColdRoundCount = a.coldRoundCount();
            coldPolicy = a.coldPolicy();
        }

        CompletableFuture<Boolean> applyColdPolicyFromCommand(java.util.function.UnaryOperator<ReplayColdPolicy> mutator) {
            return io.submitMaintenance(() -> {
                if (archive == null) tryOpenArchiveOnIoThread();
                if (archive == null) return false;
                ReplayColdPolicy next = mutator.apply(archive.coldPolicy()).sanitized();
                archive.setColdPolicy(next);
                refreshArchiveSnapshot(archive);
                coldTransfer.reconcileListener();
                return true;
            }).exceptionally(err -> {
                LOG.warn("Failed to apply cold replay policy from command", err);
                return false;
            });
        }

        private final class ColdBackend implements ReplayColdTransferServer.Backend {
            @Override public ReplayColdPolicy policy() { return coldPolicy; }
            @Override public int onlinePlayerCount() { return cachedOnlinePlayers; }
            @Override public boolean isMatchActive() { return cachedMatchActive; }
            @Override public int minecraftPort() { return Math.max(0, server.getPort()); }
            @Override public ReplayColdTransferServer.ColdStats coldStats() {
                return new ReplayColdTransferServer.ColdStats(cachedColdUsed, cachedColdLimit, cachedColdRoundCount);
            }
            @Override public Path stagingDir() { return root.resolve("cold").resolve("staging"); }
            @Override public String serverVersion() { return "habitrain_core"; }

            @Override
            public CompletableFuture<ReplayColdTransferServer.SelectedBatch> selectColdBatch(long maxBatchBytes, java.time.ZoneId zone) {
                return io.submitMaintenance(() -> {
                    if (archive == null) tryOpenArchiveOnIoThread();
                    if (archive == null) return null;
                    ReplayArchive.ColdBatchSelection sel = archive.selectColdBatch(maxBatchBytes, zone);
                    refreshArchiveSnapshot(archive);
                    if (sel == null) return null;
                    List<ReplayColdTarPackager.RoundInput> inputs = sel.rounds().stream()
                            .map(r -> new ReplayColdTarPackager.RoundInput(
                                    r.id(), r.when(), r.mapHash(), r.roundFile(), r.voiceFile(), r.roundBytes(), r.voiceBytes()))
                            .toList();
                    return new ReplayColdTransferServer.SelectedBatch(sel.batchDate(), inputs, sel.mapFiles(), sel.rawBytes());
                });
            }

            @Override
            public CompletableFuture<Integer> deleteColdRounds(Collection<UUID> ids) {
                return io.submitMaintenance(() -> {
                    if (archive == null) return 0;
                    int deleted = archive.deleteColdRounds(ids);
                    refreshArchiveSnapshot(archive);
                    return deleted;
                });
            }

            @Override
            public CompletableFuture<Void> unpinColdRounds(Collection<UUID> ids) {
                return io.submitMaintenance(() -> {
                    if (archive != null) {
                        archive.unpinColdRounds(ids);
                        refreshArchiveSnapshot(archive);
                    }
                    return null;
                });
            }
        }

        void rememberDuration(UUID roundId, int durationTicks) {
            if (roundId == null || durationTicks < 0) return;
            if (durationCache.size() > 128) durationCache.clear();
            durationCache.put(roundId, durationTicks);
        }

        boolean isArchiveOpening() {
            return archive == null && (openPending || lockBusy);
        }

        boolean isRoundInFlight(UUID roundId) {
            return roundId != null && (archivingRounds.contains(roundId)
                    || ReplayBoardService.isPublishing(roundId)
                    || MatchReplayRecorder.isPendingRound(roundId));
        }

        void registerWaitingLookup(UUID roundId, UUID playerId) {
            if (roundId == null || playerId == null) return;
            removeWaitingPlayer(playerId);
            Set<UUID> waiters = waitingLookup.get(roundId);
            if (waiters == null) {
                if (waitingLookup.size() >= MAX_WAITING_ROUNDS) return;
                waiters = new LinkedHashSet<>();
                waitingLookup.put(roundId, waiters);
            }
            if (waiters.size() < MAX_WAITERS_PER_ROUND) {
                waiters.add(playerId);
            }
        }

        void removeWaitingPlayer(UUID playerId) {
            if (playerId == null || waitingLookup.isEmpty()) return;
            var it = waitingLookup.values().iterator();
            while (it.hasNext()) {
                Set<UUID> waiters = it.next();
                waiters.remove(playerId);
                if (waiters.isEmpty()) it.remove();
            }
        }

        void notifyWaitingForRound(UUID roundId) {
            if (roundId == null || state != this) return;
            Set<UUID> waiters = waitingLookup.remove(roundId);
            if (waiters == null || waiters.isEmpty()) return;
            Request lookup = Request.lookup(roundId, "");
            for (UUID id : waiters) {
                ServerPlayer player = server.getPlayerList().getPlayer(id);
                if (player == null || !online(player) || !ServerPlayNetworking.canSend(player, Summary.TYPE)) continue;
                if (summaryLane.isLookupFor(id, roundId)) {
                    summaryLane.remove(id);
                }
                if (summaryLane.hasActive(id)) continue;
                summaryLane.startOrQueue(id, lookup, epoch -> startRead(player, lookup, summaryLane, epoch, true));
            }
        }

        void retryAllWaitingAfterOpen() {
            if (state != this || waitingLookup.isEmpty()) return;
            for (UUID roundId : List.copyOf(waitingLookup.keySet())) {
                notifyWaitingForRound(roundId);
            }
        }

        private void hydrateLatestFromArchive(ReplayArchive opened) {
            try {
                ReplayArchive.LatestEntry entry = opened.loadLatest();
                if (entry != null) {
                    rememberDuration(entry.id(), entry.packet().replay().durationTicks());
                    ReplayBoardService.restoreLatestFromArchive(server, entry.packet(), entry.map(), entry.voice());
                }
            } catch (Exception failure) {
                LOG.warn("Could not hydrate latest replay board from archive {}", root, failure);
            }
        }

        void tryOpenArchiveOnIoThread() {
            if (archive != null) return;
            try {
                ownership = ReplayArchiveOwnership.tryAcquire(root);
                if (ownership == null) {
                    lockBusy = true;
                    LOG.warn("Replay archive is already owned, will retry: {}", root);
                    return;
                }
                ReplayArchive opened = new ReplayArchive(root);
                boolean openedRecordVoice = opened.recordVoice();
                archive = opened;
                recordVoice = openedRecordVoice;
                refreshArchiveSnapshot(opened);
                coldTransfer.reconcileListener();
                lockBusy = false;
                retryDelayTicks = 20;
                LOG.debug("Opened replay archive at {} (hotRounds={}, coldRounds={}, quarantined={})",
                        root, opened.roundCount(), opened.coldRoundCount(), opened.quarantinedCount());
                hydrateLatestFromArchive(opened);
                server.execute(this::retryAllWaitingAfterOpen);
            } catch (Exception failure) {
                lockBusy = false;
                LOG.error("Could not initialize replay archive at {}, will retry", root, failure);
            } finally {
                if (archive == null) {
                    releaseOwnership();
                    nextOpenTick = server.getTickCount() + retryDelayTicks;
                    retryDelayTicks = Math.min(retryDelayTicks * 2, 20 * 60);
                }
            }
        }

        private static boolean readVoicePolicy(Path root) {
            Path config = root.resolve("record-voice.txt");
            try {
                return !Files.isRegularFile(config) || Files.size(config) > 32
                        || !Files.readString(config).strip().equalsIgnoreCase("false");
            } catch (IOException | RuntimeException failure) {
                return true;
            }
        }

        void openArchive() {
            if (archive != null || openPending || io.isShutdown()) return;
            openPending = true;
            submit(() -> {
                try {
                    tryOpenArchiveOnIoThread();
                } finally {
                    openPending = false;
                }
            }, () -> {
                openPending = false;
                lockBusy = !io.isShutdown();
                if (lockBusy) {
                    nextOpenTick = server.getTickCount() + retryDelayTicks;
                    retryDelayTicks = Math.min(retryDelayTicks * 2, 20 * 60);
                }
            });
        }

        void releaseOwnership() {
            if (ownership == null) return;
            try { ownership.close(); }
            catch (IOException failure) { LOG.warn("Could not close replay archive writer lock for {}", root, failure); }
            finally { ownership = null; }
        }

        void submit(Work work, Runnable rejected) {
            try {
                io.submitRead(() -> {
                    try { work.run(); }
                    catch (Exception failure) { LOG.warn("Replay archive I/O failed", failure); }
                });
            } catch (RejectedExecutionException busy) { rejected.run(); }
        }

        boolean online(ServerPlayer p) {
            return state == this && server.getPlayerList().getPlayer(p.getUUID()) == p;
        }

        void receive(ServerPlayer p, Request r) {
            receive(p, r, 0);
        }

        void receiveShareSession(ServerPlayer p, ReplayPackets.ShareSessionC2S packet) {
            ShareParams params = new ShareParams(
                    Double.isFinite(packet.currentTick()) ? Math.max(0.0, packet.currentTick()) : 0.0,
                    ReplayBoardSessionState.sanitizeSpeed(packet.speed()),
                    packet.paused(),
                    packet.followPlayerUuid(),
                    packet.killCloseupEnabled(),
                    packet.roofCutaway());
            receiveShareInternal(p, Request.share(packet.roundId(), packet.board()), params);
        }

        void receive(ServerPlayer p, Request r, long expectedLimit) {
            if (!online(p) || !ServerPlayNetworking.canSend(p, Reply.TYPE)) return;
            if (r.action() == BOARD_READY) {
                for (Preparing work : preparing.values()) {
                    if (near(p, work.level, r.board()) && work.marker.getBlockPos().equals(r.board()) && work.round.equals(r.round())) {
                        work.waiting.remove(p.getUUID());
                        break;
                    }
                }
                return;
            }
            if (r.action() == SHARE) {
                receiveShareInternal(p, r, ShareParams.DEFAULT);
                return;
            }
            if (!throttle.allow(r.action(), p.getUUID(), System.nanoTime())) return;

            if (r.action() == STATS || r.action() == LIMIT) {
                settings(p, r, expectedLimit);
                return;
            }
            if (r.round().equals(ReplayPackets.EMPTY)) return;
            UUID id = p.getUUID();
            TransferLane<CustomPacketPayload> lane = r.action() == VOICE ? voiceLane : summaryLane;
            if (r.action() == LOOKUP) {
                removeWaitingPlayer(id);
            }
            if (r.action() == SECTIONS && (r.missing().isEmpty() || r.missing().cardinality() > ReplayPackets.MAX_REQUESTED)) return;
            if (!lane.startOrQueue(id, r, epoch -> startRead(p, r, lane, epoch, true))) {
                ServerPlayNetworking.send(p, new Reply(r.round(), TRANSFER_BUSY));
            }
        }

        private void startRead(ServerPlayer p, Request r, TransferLane<CustomPacketPayload> lane, long epoch, boolean allowImmediateRetry) {
            UUID id = p.getUUID();
            boolean isVoice = r.action() == VOICE;
            if (!online(p) || isVoice && !ServerPlayNetworking.canSend(p, Voice.TYPE)) {
                lane.cancelIfCurrent(id, epoch);
                return;
            }
            if (isVoice) {
                if (!ServerPlayNetworking.canSend(p, ReplayPackets.VoiceExportAccessS2C.TYPE)) {
                    lane.cancelIfCurrent(id, epoch);
                    ServerPlayNetworking.send(p, new Voice(new ReplayPackets.ReplayVoiceChunkS2C(r.round(), 0, 0, new byte[0])));
                    return;
                }
                Set<UUID> visible = viewed.get(p.getUUID());
                boolean allowedViaBoard = isNearActiveBoardPlaying(p, r.round());
                if ((visible == null || !visible.contains(r.round())) && !allowedViaBoard) {
                    lane.cancelIfCurrent(id, epoch);
                    ServerPlayNetworking.send(p, new Reply(r.round(), ERROR));
                    return;
                }
            }
            boolean isAdmin = admin(p);

            submit(() -> {
                ResolvedStream resolved;
                try {
                    resolved = resolveStream(r, id, isAdmin);
                } catch (Exception failed) {
                    LOG.debug("Replay request failed for {}", r.round(), failed);
                    resolved = new ResolvedStream(FetchedStream.ofSingle(new Reply(r.round(), ERROR)), false);
                }
                ResolvedStream fetched = resolved;
                server.execute(() -> {
                    if (!online(p)) {
                        lane.cancelIfCurrent(id, epoch);
                        if (fetched.stream().packets() instanceof ReleasableIterator releasable) releasable.release();
                        return;
                    }
                    boolean wasCurrent = lane.isCurrent(id, epoch);
                    if (isVoice && isAdmin && !admin(p)) {
                        if (fetched.stream().packets() instanceof ReleasableIterator releasable) releasable.release();
                        if (lane.cancelIfCurrent(id, epoch)) {
                            if (!lane.startOrQueue(id, r, nextEpoch -> startRead(p, r, lane, nextEpoch, false))) {
                                ServerPlayNetworking.send(p, new Reply(r.round(), TRANSFER_BUSY));
                            }
                        }
                        return;
                    }
                    if (fetched.registerWaiting() && wasCurrent) {
                        if (isRoundInFlight(r.round()) || isArchiveOpening()) {
                            registerWaitingLookup(r.round(), id);
                        } else if (allowImmediateRetry) {
                            if (fetched.stream().packets() instanceof ReleasableIterator releasable) releasable.release();
                            lane.cancelIfCurrent(id, epoch);
                            Request retry = Request.lookup(r.round(), r.digest());
                            lane.startOrQueue(id, retry, nextEpoch -> startRead(p, retry, lane, nextEpoch, false));
                            return;
                        }
                    }
                    if (!lane.installIfCurrent(id, epoch, fetched.stream().packets(), fetched.stream().estimatedBytes(),
                            isVoice && isAdmin)
                            && wasCurrent && isVoice) {
                        ServerPlayNetworking.send(p, new Reply(r.round(), TRANSFER_BUSY));
                    }
                });
            }, () -> server.execute(() -> {
                if (lane.cancelIfCurrent(id, epoch) && online(p)) {
                    ServerPlayNetworking.send(p, new Reply(r.round(), TRANSFER_BUSY));
                }
            }));
        }

        private void receiveShareInternal(ServerPlayer p, Request r, ShareParams params) {
            if (!online(p) || !ServerPlayNetworking.canSend(p, Reply.TYPE)) return;
            long now = System.nanoTime();
            Long previous = lastShare.get(p.getUUID());
            if (previous != null && now - previous < 200_000_000L) return;
            lastShare.put(p.getUUID(), now);
            if (r.round().equals(ReplayPackets.EMPTY)) return;

            ServerLevel level = p.serverLevel();
            if (board(p, r.board(), level) == null) {
                ServerPlayNetworking.send(p, new Reply(r.round(), NO_TABLE));
                return;
            }
            UUID id = p.getUUID();
            if (preparing.size() >= CAPACITY || !sharing.add(id)) {
                ServerPlayNetworking.send(p, new Reply(r.round(), TABLE_BUSY));
                return;
            }
            submit(() -> {
                List<CustomPacketPayload> packets;
                try {
                    packets = fetch(r, id, true);
                } catch (Exception failed) {
                    LOG.debug("Replay share lookup failed for {}", r.round(), failed);
                    packets = List.of(new Reply(r.round(), SHARE_ERROR));
                }
                List<CustomPacketPayload> fetched = packets;
                server.execute(() -> {
                    sharing.remove(id);
                    if (!online(p)) return;
                    if (!fetched.isEmpty() && fetched.getFirst() instanceof Summary summary) {
                        share(p, r, level, summary.data(), params);
                    } else {
                        ServerPlayNetworking.send(p, new Reply(r.round(), SHARE_ERROR));
                    }
                });
            }, () -> server.execute(() -> {
                sharing.remove(id);
                if (online(p)) ServerPlayNetworking.send(p, new Reply(r.round(), SHARE_ERROR));
            }));
        }

        ResolvedStream resolveStream(Request r, UUID requesterId, boolean isAdmin) throws Exception {
            return resolveArchiveRequest(
                    r,
                    requesterId,
                    isAdmin,
                    archive,
                    ReplayBoardService.latestFallback(r.round()),
                    isArchiveOpening(),
                    isRoundInFlight(r.round()),
                    this::rememberDuration);
        }

        List<CustomPacketPayload> fetch(Request r, UUID requesterId, boolean isAdmin) throws Exception {
            ResolvedStream resolved = resolveStream(r, requesterId, isAdmin);
            List<CustomPacketPayload> packets = new ArrayList<>();
            Iterator<CustomPacketPayload> it = resolved.stream().packets();
            try {
                while (it.hasNext()) packets.add(it.next());
            } finally {
                if (it instanceof ReleasableIterator releasable) releasable.release();
            }
            return packets;
        }

        boolean admin(ServerPlayer player) {
            return player.hasPermissions(4)
                    || !server.isDedicatedServer() && server.isSingleplayerOwner(player.getGameProfile());
        }

        boolean editable(ServerPlayer player) {
            return admin(player) && (!server.isDedicatedServer() || !MenuGateService.isEnabled() || MenuGateService.isAllowed(player));
        }

        boolean allowControl(ServerPlayer player, Map<UUID, Long> requests) {
            if (!online(player)) return false;
            UUID id = player.getUUID();
            long now = System.nanoTime();
            Long previous = requests.get(id);
            if (previous != null && now - previous < 200_000_000L) return false;
            requests.put(id, now);
            return true;
        }

        void exportAccess(ServerPlayer player, UUID round) {
            if (!ServerPlayNetworking.canSend(player, ReplayPackets.VoiceExportAccessS2C.TYPE)
                    || !allowControl(player, lastExport) || ReplayPackets.EMPTY.equals(round)) return;
            UUID id = player.getUUID();
            boolean admin = admin(player);
            LastMatchReplay latest = ReplayBoardService.latestReplay(round);
            if (latest != null) {
                sendExportAccess(player, round, canExportVoice(latest, id, admin));
                return;
            }
            submit(() -> {
                boolean allowed = false;
                byte[] summary = archive == null ? null : archive.summary(round);
                if (summary != null) {
                    try {
                        LastMatchReplay decoded = ReplayArchiveData.decode(summary).replay();
                        rememberDuration(round, decoded.durationTicks());
                        allowed = canExportVoice(decoded, id, admin);
                    } catch (RuntimeException malformed) {
                        LOG.warn("Could not inspect replay voice export access for {}", round, malformed);
                    }
                }
                boolean result = allowed;
                server.execute(() -> { if (online(player)) sendExportAccess(player, round, result); });
            }, () -> LOG.debug("Replay archive busy checking voice export access for {}; client may retry", round));
        }

        void sendExportAccess(ServerPlayer player, UUID round, boolean allowed) {
            if (allowed) {
                var recent = viewed.computeIfAbsent(player.getUUID(), ignored -> new LinkedHashSet<>());
                recent.addLast(round);
                if (recent.size() > 32) recent.removeFirst();
            }
            ServerPlayNetworking.send(player, new ReplayPackets.VoiceExportAccessS2C(round, allowed));
        }

        void setVoiceRecording(ServerPlayer player, boolean enabled) {
            if (!ServerPlayNetworking.canSend(player, VoiceRecordingSettings.TYPE)
                    || !allowControl(player, lastRecording)) return;
            boolean editable = editable(player);
            if (!editable) {
                sendRecordingSettings(player, false, false);
                return;
            }
            submit(() -> {
                boolean saved = false;
                try {
                    if (archive != null) {
                        archive.setRecordVoice(enabled);
                        saved = true;
                    }
                } catch (Exception failure) {
                    LOG.warn("Could not update replay voice recording", failure);
                }
                boolean ok = saved;
                server.execute(() -> {
                    if (state != this) return;
                    if (ok) {
                        recordVoice = enabled;
                        if (!enabled) MatchVoiceRecorder.reset();
                    }
                    if (online(player)) sendRecordingSettings(player, editable, ok);
                });
            }, () -> sendRecordingSettings(player, editable, false));
        }

        void sendRecordingSettings(ServerPlayer player, boolean editable, boolean ok) {
            if (ServerPlayNetworking.canSend(player, VoiceRecordingSettings.TYPE)) {
                ServerPlayNetworking.send(player, new VoiceRecordingSettings(recordVoice, editable, ok));
            }
        }

        void settings(ServerPlayer p, Request r, long expectedLimit) {
            if (!ServerPlayNetworking.canSend(p, Settings.TYPE)) return;
            boolean editable = editable(p);
            submit(() -> {
                boolean ok = archive != null;
                try {
                    if (r.action() == LIMIT) {
                        ok = ok && editable && ReplayArchive.validLimit(r.limit())
                                && (expectedLimit == 0 || archive.limit() == expectedLimit);
                        if (ok) {
                            archive.setLimit(r.limit());
                            refreshArchiveSnapshot(archive);
                        }
                    } else if (archive != null) {
                        refreshArchiveSnapshot(archive);
                    }
                } catch (Exception failed) {
                    ok = false;
                    LOG.warn("Could not update replay archive limit", failed);
                }
                Settings info = new Settings(
                        archive == null ? 0 : archive.used(),
                        archive == null ? ReplayArchive.DEFAULT_LIMIT : archive.limit(),
                        root.toAbsolutePath().normalize().toString(),
                        editable, ok,
                        archive == null ? 0 : archive.roundCount(),
                        archive == null ? 0 : archive.quarantinedCount(),
                        archive == null ? 0L : archive.quarantinedBytes());
                ColdArchiveStatusS2C coldInfo = buildColdStatusPacket(editable, ok);
                server.execute(() -> {
                    if (!online(p)) return;
                    ServerPlayNetworking.send(p, info);
                    if (r.action() == STATS) sendRecordingSettings(p, editable, info.ok());
                    sendColdStatus(p, coldInfo);
                });
            }, () -> {
                ServerPlayNetworking.send(p, new Settings(0, ReplayArchive.DEFAULT_LIMIT, "", editable, false, 0, 0, 0L));
                if (r.action() == STATS) sendRecordingSettings(p, editable, false);
                sendColdStatus(p, buildColdStatusPacket(editable, false));
            });
        }

        ColdArchiveStatusS2C buildColdStatusPacket(boolean editable, boolean ok) {
            ReplayColdPolicy p = coldPolicy;
            ReplayColdTransferServer.RuntimeTelemetry t = coldTransfer.telemetry();
            return new ColdArchiveStatusS2C(
                    cachedColdUsed,
                    cachedColdLimit,
                    cachedColdRoundCount,
                    p.transferEnabled(),
                    p.hasPassword(),
                    p.multiplexMinecraftPort(),
                    p.standalonePort(),
                    t.effectivePort(),
                    t.standaloneListening(),
                    p.scheduleEnabled(),
                    p.windowStartMinute(),
                    p.windowEndMinute(),
                    p.zoneId(),
                    p.maxOnlinePlayers(),
                    p.pauseDuringActiveMatch(),
                    p.abortOnPlayerJoin(),
                    p.compressionLevel(),
                    p.maxBatchMiB(),
                    p.bandwidthLimitMiBps(),
                    p.autoDeleteAfterTransfer(),
                    t.gateState().wireId,
                    t.manualPassRemainingSec(),
                    t.lastTransferEpochMs(),
                    t.totalTransferredRounds(),
                    t.totalTransferredBytes(),
                    t.lastError(),
                    editable,
                    ok
            );
        }

        void sendColdStatus(ServerPlayer p, ColdArchiveStatusS2C packet) {
            if (ServerPlayNetworking.canSend(p, ColdArchiveStatusS2C.TYPE)) {
                ServerPlayNetworking.send(p, packet);
            }
        }

        void updateColdConfig(ServerPlayer p, ColdArchiveConfigUpdateC2S req) {
            if (!ServerPlayNetworking.canSend(p, ColdArchiveStatusS2C.TYPE)
                    || !allowControl(p, lastColdControl)) return;
            boolean editable = editable(p);
            if (!editable) {
                sendColdStatus(p, buildColdStatusPacket(false, false));
                return;
            }
            boolean validInput = ReplayColdPolicy.validColdLimit(req.coldLimit())
                    && req.standalonePort() >= ReplayColdPolicy.MIN_PORT
                    && req.standalonePort() <= ReplayColdPolicy.MAX_PORT
                    && req.windowStartMinute() >= 0 && req.windowStartMinute() < 1440
                    && req.windowEndMinute() >= 0 && req.windowEndMinute() < 1440
                    && ReplayColdPolicy.isValidZoneId(req.zoneId())
                    && req.maxOnlinePlayers() >= 0 && req.maxOnlinePlayers() <= ReplayColdPolicy.MAX_ONLINE_PLAYERS_CAP
                    && req.maxBatchMiB() >= ReplayColdPolicy.MIN_BATCH_MIB && req.maxBatchMiB() <= ReplayColdPolicy.MAX_BATCH_MIB
                    && req.bandwidthLimitMiBps() >= 0 && req.bandwidthLimitMiBps() <= ReplayColdPolicy.MAX_BANDWIDTH_MIBPS
                    && (req.passwordAction() == PASSWORD_KEEP
                        || req.passwordAction() == PASSWORD_CLEAR
                        || (req.passwordAction() == PASSWORD_SET && req.newPassword() != null
                            && !req.newPassword().isEmpty()
                            && req.newPassword().length() <= ReplayColdPolicy.MAX_PASSWORD_LENGTH));
            if (!validInput) {
                sendColdStatus(p, buildColdStatusPacket(editable, false));
                return;
            }
            submit(() -> {
                boolean ok = archive != null;
                try {
                    if (ok) {
                        ReplayColdPolicy current = archive.coldPolicy();
                        ReplayColdPolicy next = new ReplayColdPolicy(
                                req.coldLimit(),
                                req.transferEnabled(),
                                req.multiplexMinecraftPort(),
                                req.standalonePort(),
                                req.scheduleEnabled(),
                                req.windowStartMinute(),
                                req.windowEndMinute(),
                                ReplayColdPolicy.normalizeZoneId(req.zoneId()),
                                req.maxOnlinePlayers(),
                                req.pauseDuringActiveMatch(),
                                req.abortOnPlayerJoin(),
                                ReplayColdPolicy.normalizeCompressionLevel(req.compressionLevel()),
                                req.maxBatchMiB(),
                                req.bandwidthLimitMiBps(),
                                req.autoDeleteAfterTransfer(),
                                current.passwordSaltBase64(),
                                current.passwordIterations(),
                                current.storedKeyBase64(),
                                current.serverKeyBase64()
                        );
                        if (req.passwordAction() == PASSWORD_SET) {
                            next = next.withNewPassword(req.newPassword());
                        } else if (req.passwordAction() == PASSWORD_CLEAR) {
                            next = next.withoutPassword();
                        }
                        archive.setColdPolicy(next);
                        refreshArchiveSnapshot(archive);
                        coldTransfer.reconcileListener();
                    }
                } catch (Exception failed) {
                    ok = false;
                    LOG.warn("Could not update cold replay archive policy", failed);
                }
                ColdArchiveStatusS2C status = buildColdStatusPacket(editable, ok);
                server.execute(() -> {
                    if (online(p)) sendColdStatus(p, status);
                });
            }, () -> sendColdStatus(p, buildColdStatusPacket(editable, false)));
        }

        void handleColdAction(ServerPlayer p, ColdArchiveActionC2S req) {
            if (!ServerPlayNetworking.canSend(p, ColdArchiveStatusS2C.TYPE)
                    || !allowControl(p, lastColdControl)) return;
            boolean editable = editable(p);
            if (req.action() == ACTION_COLD_REFRESH) {
                sendColdStatus(p, buildColdStatusPacket(editable, archive != null));
                return;
            }
            if (!editable) {
                sendColdStatus(p, buildColdStatusPacket(false, false));
                return;
            }
            if (req.action() == ACTION_COLD_GRANT_MANUAL_PASS) {
                coldTransfer.grantManualPass();
                sendColdStatus(p, buildColdStatusPacket(editable, true));
            } else if (req.action() == ACTION_COLD_REVOKE_MANUAL_PASS) {
                coldTransfer.revokeManualPass();
                sendColdStatus(p, buildColdStatusPacket(editable, true));
            } else {
                sendColdStatus(p, buildColdStatusPacket(editable, false));
            }
        }

        static SettlementSummaryBoard.Marker board(ServerPlayer p, BlockPos pos, ServerLevel level) {
            if (p.isSpectator() || p.serverLevel() != level || p.distanceToSqr(pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5) > 16 * 16
                    || level.isOutsideBuildHeight(pos)) return null;
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null || !chunk.getBlockState(pos).is(SettlementSummaryBoard.BLOCK)) return null;
            return chunk.getBlockEntity(pos) instanceof SettlementSummaryBoard.Marker marker ? marker : null;
        }

        void share(ServerPlayer p, Request r, ServerLevel level, ReplayPackets.LastMatchSummaryS2C packet, ShareParams params) {
            var marker = board(p, r.board(), level);
            int status = NO_TABLE;
            if (marker != null) {
                ReplayBoardSessionState existing = marker.session();
                int existingDur = existing == null ? 0 : Math.max(0, ReplayBoardService.resolveDuration(existing.roundId()));
                boolean busyMidPlay = existing != null && existing.active()
                        && (existing.preparing() || !existing.isFinishedHold(level.getGameTime(), 0f, existingDur));
                if (busyMidPlay) {
                    status = TABLE_BUSY;
                } else {
                    Set<UUID> waiting = new HashSet<>();
                    BlockPos pos = marker.getBlockPos();
                    for (ServerPlayer player : level.players()) {
                        if (near(player, level, pos) && ServerPlayNetworking.canSend(player, Summary.TYPE)) waiting.add(player.getUUID());
                    }
                    int durationTicks = Math.max(0, packet.replay().durationTicks());
                    rememberDuration(r.round(), durationTicks);
                    double startTick = Math.clamp(params.currentTick(), 0.0, durationTicks);
                    ReplayBoardSessionState prepSession = ReplayBoardSessionState.preparing(
                            r.round(), true, startTick, params.speed(), params.paused(),
                            params.followPlayerUuid(), params.killCloseupEnabled(), params.roofCutaway());
                    marker.setSession(prepSession);
                    activeSharedBoards.put(pos.immutable(), r.round());
                    ReplayBoardService.broadcastSession(level, pos, prepSession);
                    preparing.put(marker, new Preparing(level, marker, r.round(), durationTicks, params,
                            System.nanoTime() + TimeUnit.MINUTES.toNanos(2), waiting));
                    status = SHARED;
                }
            }
            ServerPlayNetworking.send(p, new Reply(r.round(), status));
        }

        private static boolean near(ServerPlayer p, ServerLevel level, BlockPos pos) {
            return p != null && p.serverLevel() == level &&
                    p.distanceToSqr(pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5) <= 48 * 48;
        }

        void cancelPreparing(SettlementSummaryBoard.Marker marker) {
            if (marker == null) return;
            Preparing removed = preparing.remove(marker);
            if (removed != null) {
                activeSharedBoards.remove(marker.getBlockPos());
            }
        }

        void tick() {
            cachedOnlinePlayers = server.getPlayerList().getPlayerCount();
            if (server.getTickCount() % 10 == 0) {
                boolean active = false;
                for (ServerLevel lvl : server.getAllLevels()) {
                    if (MatchStateApi.hasLeftLobby(lvl)) {
                        active = true;
                        break;
                    }
                }
                cachedMatchActive = active;
            }
            if (archive == null && !openPending && !io.isShutdown() && server.getTickCount() >= nextOpenTick) openArchive();
            var shares = preparing.values().iterator();
            while (shares.hasNext()) {
                Preparing work = shares.next();
                if (work.marker.isRemoved()) {
                    activeSharedBoards.remove(work.marker.getBlockPos());
                    shares.remove();
                    continue;
                }
                work.waiting.removeIf(id -> !near(server.getPlayerList().getPlayer(id), work.level, work.marker.getBlockPos()));
                if (work.waiting.isEmpty() || System.nanoTime() - work.deadline >= 0) {
                    ReplayBoardSessionState cur = work.marker.session();
                    if (cur != null && cur.preparing() && cur.roundId().equals(work.round)) {
                        ReplayBoardSessionState started = cur.beginAt(work.level.getGameTime() + 6, work.durationTicks);
                        work.marker.setSession(started);
                        ReplayBoardService.broadcastSession(work.level, work.marker.getBlockPos(), started);
                    }
                    shares.remove();
                }
            }
            pumpLane(summaryLane, false);
            pumpLane(voiceLane, true);
            pumpLane(visualLane, true);
            summaryLane.admitWaiting();
            voiceLane.admitWaiting();
        }

        private static int estimateBytes(CustomPacketPayload payload) {
            return payload instanceof Section s ? s.data().bytes().length + 64
                    : payload instanceof VisualPackets.Page page ? page.data().length + 64
                    : payload instanceof Voice v ? v.data().bytes().length + 64
                    : payload instanceof Summary s ? s.data().prepareBroadcast() + 64 : 64;
        }

        private void pumpLane(TransferLane<CustomPacketPayload> lane, boolean isVoiceLane) {
            lane.drain(
                    id -> state == this && server.getPlayerList().getPlayer(id) != null,
                    // Let ready summary/section packets go ahead of large voice streams for the same player
                    // without ever cancelling or starving the voice lane.
                    id -> isVoiceLane && summaryLane.hasReady(id),
                    id -> {
                        ServerPlayer player = server.getPlayerList().getPlayer(id);
                        return player != null && admin(player);
                    },
                    State::estimateBytes,
                    payload -> payload instanceof Section,
                    bandwidth,
                    RATE,
                    (id, payload) -> {
                        ServerPlayer player = server.getPlayerList().getPlayer(id);
                        if (player == null || !ServerPlayNetworking.canSend(player, payload.type())) return;
                        ServerPlayNetworking.send(player, payload);
                        if (!isVoiceLane) {
                            UUID round = payload instanceof Summary s ? s.data().replay().roundId()
                                    : payload instanceof Reply r && r.status() == CACHED ? r.round() : null;
                            if (round != null) {
                                var recent = viewed.computeIfAbsent(id, ignored -> new LinkedHashSet<>());
                                recent.addLast(round);
                                if (recent.size() > 32) recent.removeFirst();
                            }
                        }
                    },
                    (id, revokedRequest) -> {
                        ServerPlayer player = server.getPlayerList().getPlayer(id);
                        if (player == null || !online(player) || revokedRequest == null || revokedRequest.action() != VOICE) {
                            return;
                        }
                        if (!lane.startOrQueue(id, revokedRequest,
                                nextEpoch -> startRead(player, revokedRequest, lane, nextEpoch, false))) {
                            ServerPlayNetworking.send(player, new Reply(revokedRequest.round(), TRANSFER_BUSY));
                        }
                    });
        }
    }

    @FunctionalInterface private interface Work { void run() throws Exception; }
}

package com.habitrain.core.game.sre.role.sins.component;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** CCA-free round-scoped reconnect store for Wrath threshold and accumulated teammate deaths. */
public final class WrathReconnectStore {
    private record RoundKey(ResourceKey<Level> dimension, String roundId) {}
    private record RoundPlayerKey(ResourceKey<Level> dimension, String roundId, UUID playerId) {}

    public record Snapshot(
            int berserkThreshold,
            int rage,
            int teammateDeaths,
            Set<UUID> countedTeammateDeaths,
            int berserkTriggers,
            boolean berserkActive) {}

    private static final Map<RoundKey, Integer> ROUND_THRESHOLDS = new ConcurrentHashMap<>();
    private static final Map<RoundPlayerKey, Snapshot> ROUND_STATES = new ConcurrentHashMap<>();

    private WrathReconnectStore() {}

    public static void recordRoundThreshold(@Nullable ResourceKey<Level> dimension, @Nullable String roundId, int threshold) {
        if (dimension != null && roundId != null && !roundId.isBlank()) {
            ROUND_THRESHOLDS.put(new RoundKey(dimension, roundId), Math.max(1, threshold));
        }
    }

    public static @Nullable Integer getRoundThreshold(@Nullable ResourceKey<Level> dimension, @Nullable String roundId) {
        if (dimension == null || roundId == null || roundId.isBlank()) return null;
        return ROUND_THRESHOLDS.get(new RoundKey(dimension, roundId));
    }

    public static void save(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                            @Nullable UUID playerId, Snapshot snapshot) {
        if (dimension == null || roundId == null || roundId.isBlank() || playerId == null || snapshot == null) {
            return;
        }
        ROUND_STATES.put(new RoundPlayerKey(dimension, roundId, playerId),
                new Snapshot(Math.max(1, snapshot.berserkThreshold()), snapshot.rage(), snapshot.teammateDeaths(),
                        Set.copyOf(snapshot.countedTeammateDeaths()), snapshot.berserkTriggers(), snapshot.berserkActive()));
    }

    public static @Nullable Snapshot get(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                                         @Nullable UUID playerId) {
        if (dimension == null || roundId == null || roundId.isBlank() || playerId == null) {
            return null;
        }
        return ROUND_STATES.get(new RoundPlayerKey(dimension, roundId, playerId));
    }

    /** Restores snapshot or falls back to the round's computed threshold; returns null if neither exists. */
    public static @Nullable Snapshot restore(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                                             @Nullable UUID playerId, boolean psychoActiveNow) {
        Snapshot existing = get(dimension, roundId, playerId);
        if (existing != null) {
            return new Snapshot(Math.max(1, existing.berserkThreshold()), existing.rage(), existing.teammateDeaths(),
                    existing.countedTeammateDeaths(), existing.berserkTriggers(), psychoActiveNow);
        }
        Integer threshold = getRoundThreshold(dimension, roundId);
        if (threshold != null) {
            return new Snapshot(Math.max(1, threshold), 0, 0, Set.of(), 0, psychoActiveNow);
        }
        return null;
    }

    /** Applies one teammate death to a snapshot and returns the updated snapshot plus whether berserk triggered. */
    public record DeathUpdate(Snapshot snapshot, boolean counted, boolean triggeredBerserk) {}

    public static DeathUpdate applyTeammateDeath(Snapshot current, UUID deadId) {
        if (current == null || deadId == null || current.countedTeammateDeaths().contains(deadId)) {
            return new DeathUpdate(current, false, false);
        }
        Set<UUID> nextIds = new HashSet<>(current.countedTeammateDeaths());
        nextIds.add(deadId);
        int nextRage = current.rage() + 1;
        int nextDeaths = current.teammateDeaths() + 1;
        int threshold = Math.max(1, current.berserkThreshold());
        int dueTriggers = nextDeaths / threshold;
        boolean triggered = dueTriggers > current.berserkTriggers();
        int nextTriggers = triggered ? dueTriggers : current.berserkTriggers();
        Snapshot updated = new Snapshot(threshold, nextRage, nextDeaths, Set.copyOf(nextIds),
                nextTriggers, current.berserkActive() || triggered);
        return new DeathUpdate(updated, true, triggered);
    }

    public static void clearPlayer(@Nullable UUID playerId) {
        if (playerId != null) {
            ROUND_STATES.keySet().removeIf(k -> k.playerId().equals(playerId));
        }
    }

    public static void resetRound(@Nullable ResourceKey<Level> dimension) {
        if (dimension != null) {
            ROUND_THRESHOLDS.keySet().removeIf(k -> k.dimension().equals(dimension));
            ROUND_STATES.keySet().removeIf(k -> k.dimension().equals(dimension));
        }
    }

    public static void clearAll() {
        ROUND_THRESHOLDS.clear();
        ROUND_STATES.clear();
    }
}

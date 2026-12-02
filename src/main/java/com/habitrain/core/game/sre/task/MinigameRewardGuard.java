package com.habitrain.core.game.sre.task;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Defense-in-depth Core guard for minigame extra rewards: enforces running match,
 * eligible player, and single settlement per completion event / block cooldown window.
 */
public final class MinigameRewardGuard {
    private record ClaimKey(ResourceKey<Level> dimension, String roundId, UUID playerId, long blockPos, String minigameId) {}

    /** Minimum tick gap before the same player may claim another reward on the exact same block in one round. */
    static final long DUPLICATE_SETTLEMENT_WINDOW_TICKS = 20L;

    private static final Map<ClaimKey, Long> LAST_SETTLED_TICK = new ConcurrentHashMap<>();

    private MinigameRewardGuard() {}

    public static boolean tryClaim(boolean upstreamSucceeded,
                                   boolean matchRunning,
                                   boolean minigameQuestEnabled,
                                   boolean playerAliveAndEligible,
                                   @Nullable ResourceKey<Level> dimension,
                                   @Nullable String roundId,
                                   @Nullable UUID playerId,
                                   @Nullable BlockPos pos,
                                   @Nullable String minigameId,
                                   long gameTime) {
        if (!upstreamSucceeded || !matchRunning || !minigameQuestEnabled || !playerAliveAndEligible) {
            return false;
        }
        if (dimension == null || roundId == null || roundId.isBlank()
                || playerId == null || pos == null || minigameId == null || minigameId.isBlank()) {
            return false;
        }
        ClaimKey key = new ClaimKey(dimension, roundId, playerId, pos.asLong(), minigameId);
        Long previous = LAST_SETTLED_TICK.get(key);
        if (previous != null && gameTime >= previous && gameTime - previous < DUPLICATE_SETTLEMENT_WINDOW_TICKS) {
            return false;
        }
        LAST_SETTLED_TICK.put(key, gameTime);
        return true;
    }

    public static void resetRound(@Nullable ResourceKey<Level> dimension) {
        if (dimension != null) {
            LAST_SETTLED_TICK.keySet().removeIf(k -> k.dimension().equals(dimension));
        }
    }

    public static void clearAll() {
        LAST_SETTLED_TICK.clear();
    }
}

package com.habitrain.core.game.sre.role.sins.component;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** CCA-free round-scoped reconnect store and audio-thread sleeping index for Sloth. */
public final class SlothReconnectStore {
    public enum ReleaseReason {
        NONE,
        SHIELD_BROKEN,
        ELIMINATED,
        ROUND_RESET
    }

    private record RoundPlayerKey(ResourceKey<Level> dimension, String roundId, UUID playerId) {}

    public record State(
            boolean forceNextSleepTask,
            int completedSleepTasks,
            boolean inducedThisRound,
            boolean inducedSleeping,
            @Nullable UUID inducedBySloth,
            ReleaseReason releaseReason,
            boolean slothWinTriggered,
            double sleepX,
            double sleepY,
            double sleepZ,
            float sleepYaw,
            float sleepPitch,
            BlockPos sleepPos) {}

    private static final Map<RoundPlayerKey, State> ROUND_STATES = new ConcurrentHashMap<>();
    private static final Set<UUID> SLEEPING_PLAYERS = ConcurrentHashMap.newKeySet();

    private SlothReconnectStore() {}

    public static void save(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                            @Nullable UUID playerId, State state) {
        if (dimension == null || roundId == null || roundId.isBlank() || playerId == null || state == null) {
            return;
        }
        ROUND_STATES.put(new RoundPlayerKey(dimension, roundId, playerId), state);
    }

    public static @Nullable State get(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                                      @Nullable UUID playerId) {
        if (dimension == null || roundId == null || roundId.isBlank() || playerId == null) {
            return null;
        }
        return ROUND_STATES.get(new RoundPlayerKey(dimension, roundId, playerId));
    }

    /** Reconciles saved Sloth state on reconnect, updating audio-thread sleeping index and release reason. */
    public static @Nullable State restoreOnReconnect(@Nullable ResourceKey<Level> dimension,
                                                     @Nullable String roundId,
                                                     @Nullable UUID playerId,
                                                     boolean aliveAndSurvival) {
        State saved = get(dimension, roundId, playerId);
        if (saved == null || playerId == null) {
            return null;
        }
        boolean forceNext = aliveAndSurvival && saved.forceNextSleepTask();
        if (saved.inducedSleeping() && saved.releaseReason() == ReleaseReason.NONE) {
            if (aliveAndSurvival) {
                SLEEPING_PLAYERS.add(playerId);
                State restored = new State(forceNext, saved.completedSleepTasks(), saved.inducedThisRound(),
                        true, saved.inducedBySloth(), ReleaseReason.NONE, saved.slothWinTriggered(),
                        saved.sleepX(), saved.sleepY(), saved.sleepZ(),
                        saved.sleepYaw(), saved.sleepPitch(), saved.sleepPos());
                save(dimension, roundId, playerId, restored);
                return restored;
            }
            SLEEPING_PLAYERS.remove(playerId);
            State released = new State(false, saved.completedSleepTasks(), saved.inducedThisRound(),
                    false, null, ReleaseReason.ELIMINATED, saved.slothWinTriggered(),
                    0.0D, 0.0D, 0.0D, 0.0F, 0.0F, BlockPos.ZERO);
            save(dimension, roundId, playerId, released);
            return released;
        }
        SLEEPING_PLAYERS.remove(playerId);
        return new State(forceNext, saved.completedSleepTasks(), saved.inducedThisRound(),
                false, null, saved.releaseReason(), saved.slothWinTriggered(),
                0.0D, 0.0D, 0.0D, 0.0F, 0.0F, BlockPos.ZERO);
    }

    public static boolean wasInducedThisRound(@Nullable ResourceKey<Level> dimension,
                                              @Nullable String roundId,
                                              @Nullable UUID playerId) {
        State s = get(dimension, roundId, playerId);
        return s != null && s.inducedThisRound();
    }

    public static void markSleeping(@Nullable UUID playerId) {
        if (playerId != null) SLEEPING_PLAYERS.add(playerId);
    }

    public static void unmarkSleeping(@Nullable UUID playerId) {
        if (playerId != null) SLEEPING_PLAYERS.remove(playerId);
    }

    public static boolean isSleeping(@Nullable UUID playerId) {
        return playerId != null && SLEEPING_PLAYERS.contains(playerId);
    }

    public static void clearPlayer(@Nullable UUID playerId) {
        if (playerId != null) {
            ROUND_STATES.keySet().removeIf(k -> k.playerId().equals(playerId));
            SLEEPING_PLAYERS.remove(playerId);
        }
    }

    public static void resetRound(@Nullable ResourceKey<Level> dimension) {
        if (dimension == null) return;
        ROUND_STATES.entrySet().removeIf(entry -> {
            if (entry.getKey().dimension().equals(dimension)) {
                SLEEPING_PLAYERS.remove(entry.getKey().playerId());
                return true;
            }
            return false;
        });
    }

    public static void clearAll() {
        ROUND_STATES.clear();
        SLEEPING_PLAYERS.clear();
    }
}

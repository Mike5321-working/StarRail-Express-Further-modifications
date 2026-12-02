package com.habitrain.core.game.sre.role.shop;

import io.wifi.starrailexpress.util.ShopEntry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** CCA-free round-scoped reconnect store for red-apple fixed shop quotes. */
public final class AppleShopReconnectStore {
    private record RoundPlayerKey(ResourceKey<Level> dimension, String roundId, UUID playerId) {}

    public record Snapshot(
            String role,
            long settlesAt,
            long seed,
            long secretSalt,
            int syncedFrame,
            long revision,
            boolean settled,
            Map<Integer, ApplePriceState.Quote<AppleShopSignature>> quotes,
            int shopSize) {}

    private static final Map<RoundPlayerKey, Snapshot> ROUND_STATES = new ConcurrentHashMap<>();

    private AppleShopReconnectStore() {}

    public static void save(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                            @Nullable UUID playerId, ApplePriceState<AppleShopSignature> state, int shopSize) {
        if (dimension == null || roundId == null || roundId.isBlank() || playerId == null
                || state == null || state.isEmpty()) {
            return;
        }
        ROUND_STATES.put(new RoundPlayerKey(dimension, roundId, playerId),
                new Snapshot(state.role(), state.settlesAt(), state.seed(), state.secretSalt(),
                        state.syncedFrame(), state.revision(), state.settled(), state.quotes(), shopSize));
    }

    /**
     * Restores a saved red-apple quote into {@code target} if the player is still alive in the same round
     * with the same role and matching shop signatures; otherwise clears and invalidates the saved snapshot.
     */
    public static int restore(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                              @Nullable UUID playerId, @Nullable String currentRole,
                              boolean aliveAndEligible, @Nullable List<ShopEntry> entries, long now,
                              ApplePriceState<AppleShopSignature> target) {
        if (dimension == null || roundId == null || roundId.isBlank() || playerId == null) {
            target.clear();
            return 0;
        }
        RoundPlayerKey key = new RoundPlayerKey(dimension, roundId, playerId);
        Snapshot snap = ROUND_STATES.get(key);
        if (snap == null) {
            target.clear();
            return 0;
        }
        if (!aliveAndEligible || currentRole == null || !snap.role().equals(currentRole)
                || entries == null || !matchesShop(entries, snap)) {
            ROUND_STATES.remove(key);
            target.clear();
            return 0;
        }
        target.applyWithSecret(snap.role(), snap.settlesAt(), snap.seed(), snap.secretSalt(),
                snap.syncedFrame(), snap.revision(), snap.settled(), snap.quotes());
        if (!target.settle(now)) {
            target.advanceSyncedFrame(now);
        }
        save(dimension, roundId, playerId, target, snap.shopSize());
        return snap.shopSize();
    }

    private static boolean matchesShop(List<ShopEntry> entries, Snapshot snap) {
        if (entries.size() != snap.shopSize()) return false;
        for (var e : snap.quotes().entrySet()) {
            int idx = e.getKey();
            if (idx < 0 || idx >= entries.size() || !e.getValue().signature().matches(entries.get(idx))) {
                return false;
            }
        }
        return true;
    }

    public static void clearPlayer(@Nullable UUID playerId) {
        if (playerId != null) {
            ROUND_STATES.keySet().removeIf(k -> k.playerId().equals(playerId));
        }
    }

    public static void resetRound(@Nullable ResourceKey<Level> dimension) {
        if (dimension != null) {
            ROUND_STATES.keySet().removeIf(k -> k.dimension().equals(dimension));
        }
    }

    public static void clearAll() {
        ROUND_STATES.clear();
    }
}

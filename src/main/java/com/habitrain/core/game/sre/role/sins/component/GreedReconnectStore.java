package com.habitrain.core.game.sre.role.sins.component;

import com.habitrain.core.game.sre.role.sins.item.GreedPouchItem;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CCA-free round-scoped reconnect store and pouch adoption reconciler for Greed.
 */
public final class GreedReconnectStore {
    private record RoundPlayerKey(ResourceKey<Level> dimension, String roundId, UUID playerId) {}

    public record Snapshot(
            int targetCount,
            List<ItemStack> storedItems,
            Set<String> collectedTypeIds,
            boolean pouchGiven,
            boolean collectionComplete,
            boolean estateDistributed,
            int incomeRemainder) {}

    public record ReconcileResult(
            boolean restored,
            int targetCount,
            List<ItemStack> storedItems,
            Set<String> collectedTypeIds,
            boolean pouchGiven,
            boolean collectionComplete,
            boolean estateDistributed,
            int incomeRemainder,
            boolean needsNewPouch) {}

    private static final Map<RoundPlayerKey, Snapshot> ROUND_STATES = new ConcurrentHashMap<>();

    private GreedReconnectStore() {}

    public static void save(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                            @Nullable UUID playerId, Snapshot snapshot) {
        if (dimension == null || roundId == null || roundId.isBlank() || playerId == null || snapshot == null) {
            return;
        }
        List<ItemStack> copies = snapshot.storedItems().stream()
                .filter(s -> s != null && !s.isEmpty())
                .map(ItemStack::copy)
                .toList();
        ROUND_STATES.put(new RoundPlayerKey(dimension, roundId, playerId),
                new Snapshot(snapshot.targetCount(), copies, Set.copyOf(snapshot.collectedTypeIds()),
                        snapshot.pouchGiven(), snapshot.collectionComplete(),
                        snapshot.estateDistributed(), snapshot.incomeRemainder()));
    }

    public static @Nullable Snapshot get(@Nullable ResourceKey<Level> dimension, @Nullable String roundId,
                                         @Nullable UUID playerId) {
        if (dimension == null || roundId == null || roundId.isBlank() || playerId == null) {
            return null;
        }
        return ROUND_STATES.get(new RoundPlayerKey(dimension, roundId, playerId));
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

    /**
     * Adopts an intact same-round bound pouch (preserving physical ItemStack components and counts),
     * strips stale pouches from previous rounds, collapses duplicate same-round pouches, and reconciles
     * collected types against the round snapshot.
     */
    public static ReconcileResult reconcileOnReconnect(Player owner,
                                                       @Nullable HolderLookup.Provider registries,
                                                       @Nullable ResourceKey<Level> dimension,
                                                       @Nullable String roundId,
                                                       int fallbackTarget) {
        if (owner == null) {
            return new ReconcileResult(false, 0, List.of(), Set.of(), false, false, false, 0, false);
        }
        ItemStack adoptedPouch = ItemStack.EMPTY;
        List<ItemStack> duplicatePouchItems = new ArrayList<>();

        var inv = owner.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!GreedPouchItem.isBoundPouchOf(owner, s)) {
                continue;
            }
            if (roundId != null && !roundId.isBlank()
                    && !GreedPouchItem.isBoundPouchForRound(owner, s, roundId)) {
                inv.setItem(i, ItemStack.EMPTY);
                continue;
            }
            if (adoptedPouch.isEmpty()) {
                adoptedPouch = s;
                if (roundId != null && !roundId.isBlank() && GreedPouchItem.getRoundId(adoptedPouch) == null) {
                    GreedPouchItem.setRoundId(adoptedPouch, roundId);
                }
            } else {
                duplicatePouchItems.addAll(GreedPouchItem.getStoredItems(s, registries));
                inv.setItem(i, ItemStack.EMPTY);
            }
        }
        try {
            if (owner.containerMenu != null) {
                ItemStack cursor = owner.containerMenu.getCarried();
                if (GreedPouchItem.isBoundPouchOf(owner, cursor)) {
                    if (roundId != null && !roundId.isBlank()
                            && !GreedPouchItem.isBoundPouchForRound(owner, cursor, roundId)) {
                        owner.containerMenu.setCarried(ItemStack.EMPTY);
                    } else if (adoptedPouch.isEmpty()) {
                        adoptedPouch = cursor;
                        if (roundId != null && !roundId.isBlank() && GreedPouchItem.getRoundId(adoptedPouch) == null) {
                            GreedPouchItem.setRoundId(adoptedPouch, roundId);
                        }
                    } else {
                        duplicatePouchItems.addAll(GreedPouchItem.getStoredItems(cursor, registries));
                        owner.containerMenu.setCarried(ItemStack.EMPTY);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        Snapshot snap = get(dimension, roundId, owner.getUUID());
        if (adoptedPouch.isEmpty() && snap == null) {
            return new ReconcileResult(false, 0, List.of(), Set.of(), false, false, false, 0, false);
        }

        int targetCount = (snap != null && snap.targetCount() > 0)
                ? snap.targetCount()
                : Math.max(1, fallbackTarget);
        boolean collectionComplete = snap != null && snap.collectionComplete();
        boolean estateDistributed = snap != null && snap.estateDistributed();
        int incomeRemainder = snap != null ? snap.incomeRemainder() : 0;

        List<ItemStack> storedItems = new ArrayList<>();
        boolean pouchGiven;
        boolean needsNewPouch = false;

        if (!adoptedPouch.isEmpty()) {
            pouchGiven = true;
            for (ItemStack extra : duplicatePouchItems) {
                if (GreedPouchItem.canStore(extra)) {
                    GreedPouchItem.insert(adoptedPouch, extra.copy());
                }
            }
            List<ItemStack> actualVisible = GreedPouchItem.getBundleItems(adoptedPouch);
            List<ItemStack> ledger = registries != null
                    ? GreedPouchItem.getLedgerItems(adoptedPouch, registries)
                    : List.of();
            if (actualVisible.isEmpty() && !ledger.isEmpty()) {
                storedItems.addAll(ledger.stream().map(ItemStack::copy).toList());
                if (registries != null) {
                    GreedPouchItem.setStoredItems(adoptedPouch, storedItems, registries);
                }
            } else if (actualVisible.isEmpty() && snap != null && !snap.storedItems().isEmpty()) {
                storedItems.addAll(snap.storedItems().stream().map(ItemStack::copy).toList());
                if (registries != null) {
                    GreedPouchItem.setStoredItems(adoptedPouch, storedItems, registries);
                }
            } else {
                Map<String, ItemStack> merged = new LinkedHashMap<>();
                for (ItemStack stack : actualVisible) addStoredById(merged, stack);
                for (ItemStack stack : ledger) addStoredById(merged, stack);
                if (snap != null) {
                    List<ItemStack> expectedSnapVisible = GreedPouchItem.getDisplayableItems(snap.storedItems());
                    Set<String> snapVisibleIds = itemIds(expectedSnapVisible);
                    for (ItemStack stack : snap.storedItems()) {
                        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                        if (id != null && !snapVisibleIds.contains(id.toString())) {
                            addStoredById(merged, stack);
                        }
                    }
                }
                storedItems.addAll(merged.values());
                if (registries != null) {
                    GreedPouchItem.setCustomDataBackup(adoptedPouch, storedItems, registries);
                }
                GreedPouchItem.fillBundleFromLedger(adoptedPouch, storedItems);
            }
        } else {
            pouchGiven = false;
            needsNewPouch = true;
            storedItems.addAll(snap.storedItems().stream().map(ItemStack::copy).toList());
        }

        Set<String> collectedIds = itemIds(storedItems);
        save(dimension, roundId, owner.getUUID(),
                new Snapshot(targetCount, storedItems, collectedIds,
                        pouchGiven || needsNewPouch, collectionComplete, estateDistributed, incomeRemainder));
        return new ReconcileResult(true, targetCount, storedItems, collectedIds,
                pouchGiven, collectionComplete, estateDistributed, incomeRemainder, needsNewPouch);
    }

    private static void addStoredById(Map<String, ItemStack> target, ItemStack stack) {
        if (!GreedPouchItem.canStore(stack)) return;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (id != null) target.putIfAbsent(id.toString(), stack.copyWithCount(1));
    }

    private static Set<String> itemIds(List<ItemStack> stacks) {
        Set<String> ids = new java.util.HashSet<>();
        if (stacks == null) return ids;
        for (ItemStack stack : stacks) {
            if (stack == null || stack.isEmpty() || GreedPouchItem.isGreedPouch(stack)) continue;
            ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            if (id != null) ids.add(id.toString());
        }
        return ids;
    }
}

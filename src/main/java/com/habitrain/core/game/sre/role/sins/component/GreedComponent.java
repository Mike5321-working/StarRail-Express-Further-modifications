package com.habitrain.core.game.sre.role.sins.component;

import com.habitrain.core.HabiTrainCore;
import com.habitrain.core.game.sre.role.HabiRoles;
import com.habitrain.core.game.sre.role.HabiRoundSession;
import com.habitrain.core.game.sre.role.sins.SevenSins;
import com.habitrain.core.game.sre.role.sins.item.GreedPouchItem;
import com.habitrain.core.game.sre.role.sins.win.SinVictoryHooks;
import io.wifi.starrailexpress.api.RoleComponent;
import io.wifi.starrailexpress.cca.SREGameWorldComponent;
import io.wifi.starrailexpress.game.GameUtils;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.ladysnake.cca.api.v3.component.ComponentKey;
import org.ladysnake.cca.api.v3.component.ComponentRegistry;
import org.ladysnake.cca.api.v3.component.tick.ServerTickingComponent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Greed's bound collection and round state. */
public final class GreedComponent implements RoleComponent, ServerTickingComponent {
    public static final ComponentKey<GreedComponent> KEY =
            ComponentRegistry.getOrCreate(HabiTrainCore.id("sin_greed"), GreedComponent.class);

    private final Player player;

    /** Fixed for the round after init. */
    private int targetCount;
    private final Set<String> collectedTypeIds = new HashSet<>();
    /** Exact physical contents of the bound pouch, including components/NBT. */
    private final List<ItemStack> storedItems = new ArrayList<>();
    private boolean pouchGiven;
    private boolean collectionComplete;
    private long lastPouchResyncTick = -1;
    private boolean estateDistributed;
    private int incomeRemainder;
    private @Nullable String activeRoundId;

    public GreedComponent(Player player) {
        this.player = player;
    }

    @Override
    public Player getPlayer() {
        return player;
    }

    public int getTargetCount() {
        return targetCount;
    }

    public int getCollectedCount() {
        return collectedTypeIds.size();
    }

    public Set<String> getCollectedTypeIds() {
        return Collections.unmodifiableSet(collectedTypeIds);
    }

    public List<ItemStack> getStoredItems() {
        return storedItems.stream().map(ItemStack::copy).toList();
    }

    public boolean isCollectionComplete() {
        return collectionComplete;
    }

    public boolean isPouchGiven() {
        return pouchGiven;
    }

    /**
     * Add a collected type id and physical stack to pouch storage.
     *
     * @return true if the type was newly added
     */
    public boolean addStoredItem(ServerPlayer self, ItemStack actualItem) {
        return addStoredItem(self, actualItem, true);
    }

    public boolean addStoredItem(ServerPlayer self, ItemStack actualItem, boolean announce) {
        if (self == null || collectionComplete || !GreedPouchItem.canStore(actualItem)) {
            return false;
        }
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(actualItem.getItem());
        if (id == null) return false;
        String itemId = id.toString();
        if (collectedTypeIds.contains(itemId)) return false;
        ItemStack stored = actualItem.copyWithCount(1);
        ItemStack pouch = findOwnPouch(self);
        if (pouch.isEmpty() || GreedPouchItem.insert(pouch, stored.copy()) == 0) return false;
        storedItems.add(stored);
        boolean fresh = collectedTypeIds.add(itemId);
        saveSnapshotForCurrentPlayer();
        KEY.sync(self);
        GreedPouchItem.setCustomDataBackup(pouch, storedItems, self.registryAccess());
        if (fresh && announce) {
            self.displayClientMessage(
                    Component.translatable(
                            "message.habitrain_core.sin_greed.absorb_new",
                            stored.getHoverName().getString(),
                            collectedTypeIds.size(),
                            Math.max(1, targetCount)
                    ),
                    true
            );
            checkAndTriggerWin(self);
        }
        return fresh;
    }

    @Override
    public void init() {
        clear();
        if (!(player instanceof ServerPlayer sp) || !(sp.level() instanceof ServerLevel level)) {
            return;
        }
        activeRoundId = HabiRoundSession.currentRoundId(level);
        targetCount = computeTarget(level);
        givePouch(sp, activeRoundId);
        saveSnapshot(level.dimension(), activeRoundId, sp.getUUID());
        sp.displayClientMessage(
                Component.translatable(
                        "message.habitrain_core.sin_greed.target",
                        targetCount,
                        getCollectedCount()
                ),
                false
        );
        KEY.sync(player);
    }

    /**
     * Same-round reconnect recovery: adopts the player's intact same-round bound pouch
     * (preserving exact physical ItemStack components and counts), removes stale pouches
     * from earlier rounds and merges duplicates, and falls back to fresh {@link #init()}
     * only when no same-round pouch or state exists.
     */
    public void restoreOnReconnect(ServerPlayer sp, @Nullable String roundId) {
        if (sp == null || !(sp.level() instanceof ServerLevel level)) {
            return;
        }
        String effectiveRound = (roundId != null && !roundId.isBlank())
                ? roundId
                : HabiRoundSession.currentRoundId(level);
        var reconciled = GreedReconnectStore.reconcileOnReconnect(
                sp, sp.registryAccess(), level.dimension(), effectiveRound, computeTarget(level));
        if (!reconciled.restored()) {
            init();
            return;
        }
        activeRoundId = effectiveRound;
        targetCount = reconciled.targetCount();
        storedItems.clear();
        storedItems.addAll(reconciled.storedItems());
        collectedTypeIds.clear();
        collectedTypeIds.addAll(reconciled.collectedTypeIds());
        pouchGiven = reconciled.pouchGiven();
        collectionComplete = reconciled.collectionComplete();
        estateDistributed = reconciled.estateDistributed();
        incomeRemainder = reconciled.incomeRemainder();
        lastPouchResyncTick = -1;
        if (reconciled.needsNewPouch()) {
            givePouch(sp, effectiveRound);
        }
        saveSnapshot(level.dimension(), effectiveRound, sp.getUUID());
        KEY.sync(sp);
    }

    /** Retires Greed state when the player loses the role or joins as another role. */
    public static void retireRole(@Nullable Player player) {
        if (player == null) return;
        GreedReconnectStore.clearPlayer(player.getUUID());
        try {
            var inv = player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                if (GreedPouchItem.isBoundPouchOf(player, inv.getItem(i))) {
                    inv.setItem(i, ItemStack.EMPTY);
                }
            }
            if (player.containerMenu != null && GreedPouchItem.isBoundPouchOf(player, player.containerMenu.getCarried())) {
                player.containerMenu.setCarried(ItemStack.EMPTY);
            }
        } catch (Throwable ignored) {
        }
        try {
            KEY.get(player).clear();
        } catch (Throwable ignored) {
        }
    }

    public static void clearPlayerSnapshots(@Nullable UUID playerId) {
        GreedReconnectStore.clearPlayer(playerId);
    }

    public static void resetRound(@Nullable ResourceKey<Level> dimension) {
        GreedReconnectStore.resetRound(dimension);
    }

    public static void clearRuntimeState() {
        GreedReconnectStore.clearAll();
    }

    private void saveSnapshot(@Nullable ResourceKey<Level> dimension, @Nullable String roundId, @Nullable UUID playerId) {
        GreedReconnectStore.save(dimension, roundId, playerId,
                new GreedReconnectStore.Snapshot(
                        targetCount, storedItems, collectedTypeIds,
                        pouchGiven, collectionComplete, estateDistributed, incomeRemainder));
    }

    private void saveSnapshotForCurrentPlayer() {
        if (player == null || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        String roundId = activeRoundId != null ? activeRoundId : HabiRoundSession.currentRoundId(level);
        if (roundId != null) {
            activeRoundId = roundId;
            saveSnapshot(level.dimension(), roundId, player.getUUID());
        }
    }

    @Override
    public void clear() {
        boolean dirty = targetCount != 0 || !collectedTypeIds.isEmpty() || !storedItems.isEmpty()
                || pouchGiven || collectionComplete || lastPouchResyncTick != -1
                || estateDistributed || incomeRemainder != 0 || activeRoundId != null;
        if (!dirty) {
            return;
        }
        targetCount = 0;
        collectedTypeIds.clear();
        storedItems.clear();
        pouchGiven = false;
        collectionComplete = false;
        lastPouchResyncTick = -1;
        estateDistributed = false;
        incomeRemainder = 0;
        activeRoundId = null;
        if (player != null && player.level() != null && !player.level().isClientSide()) {
            try {
                KEY.sync(player);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Win at ceil(starting population / 3) - 1 kinds, with at least one kind required.
     */
    public static int computeTarget(ServerLevel level) {
        int start = resolveStartPlayers(level);
        return GreedPolicy.collectionTarget(start);
    }

    public boolean claimEstate() {
        if (estateDistributed) return false;
        estateDistributed = true;
        saveSnapshotForCurrentPlayer();
        return true;
    }

    public int tax(int amount, boolean innocent) {
        var share = GreedPolicy.incomeShare(amount, innocent, incomeRemainder);
        incomeRemainder = share.remainder();
        saveSnapshotForCurrentPlayer();
        return share.coins();
    }

    static int resolveStartPlayers(ServerLevel level) {
        if (level == null) return 1;
        try {
            SREGameWorldComponent game = SREGameWorldComponent.KEY.get(level);
            if (game != null) {
                int starting = game.getStartingPlayerCount();
                if (starting > 0) return starting;
                int count = game.getPlayerCount();
                if (count > 0) return count;
                if (game.getRoles() != null && !game.getRoles().isEmpty()) {
                    return game.getRoles().size();
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            int ready = GameUtils.getParticipatingPlayerCount(level);
            if (ready > 0) return ready;
        } catch (Throwable ignored) {
        }
        int online = 0;
        for (ServerPlayer p : level.players()) {
            if (p != null && !p.isSpectator()) online++;
        }
        return Math.max(1, online);
    }

    private void givePouch(ServerPlayer sp) {
        String roundId = activeRoundId;
        if (roundId == null && sp.level() instanceof ServerLevel level) {
            roundId = HabiRoundSession.currentRoundId(level);
            activeRoundId = roundId;
        }
        givePouch(sp, roundId);
    }

    private void givePouch(ServerPlayer sp, @Nullable String roundId) {
        // Remove previous own pouches to avoid duplicates on re-init
        for (int i = 0; i < sp.getInventory().getContainerSize(); i++) {
            ItemStack s = sp.getInventory().getItem(i);
            if (GreedPouchItem.isBoundPouchOf(sp, s)) {
                sp.getInventory().setItem(i, ItemStack.EMPTY);
            }
        }
        ItemStack pouch = GreedPouchItem.createBoundPouch(sp, roundId);
        if (!sp.getInventory().add(pouch)) {
            // Prefer keep on player; if full, force into slot 0 and preserve the
            // displaced item by dropping it instead of silently overwriting it.
            ItemStack displaced = sp.getInventory().getItem(0);
            if (!displaced.isEmpty()) {
                sp.drop(displaced, false, false);
            }
            sp.getInventory().setItem(0, pouch);
        }
        pouchGiven = true;
        GreedPouchItem.setStoredItems(pouch, storedItems, sp.registryAccess());
        saveSnapshotForCurrentPlayer();
        HabiTrainCore.LOGGER.info("[Greed] gave bound pouch to {} target={} round={}",
                sp.getGameProfile().getName(), targetCount, roundId);
    }

    /**
     * Absorb one item type from the other hand into the collection set.
     *
     * @return true if handled (new or duplicate type)
     */
    public boolean tryAbsorbOtherHand(ServerPlayer self, ItemStack other) {
        if (self == null || other == null || other.isEmpty()) return false;
        if (!GreedPouchItem.canStore(other)) {
            self.displayClientMessage(Component.translatable("message.habitrain_core.sin_greed.forbidden_item"), true);
            return true;
        }
        if (GreedPouchItem.isGreedPouch(other)) return false;
        if (other.is(Items.AIR)) return false;
        if (collectionComplete) return false;

        // Reconcile inventory clicks before checking the hand insertion and its capacity.
        resyncFromPhysicalPouch(self);
        if (GreedPouchItem.storedCount(findOwnPouch(self)) >= GreedPouchItem.CAPACITY) {
            self.displayClientMessage(Component.translatable("message.habitrain_core.sin_greed.full"), true);
            return true;
        }

        ResourceLocation id = BuiltInRegistries.ITEM.getKey(other.getItem());
        if (id == null) return false;
        ItemStack stored = other.copyWithCount(1);
        // Quiet add — we announce once here (avoids double message with addStoredItem).
        boolean fresh = addStoredItem(self, stored, false);

        if (fresh) {
            self.displayClientMessage(
                    Component.translatable(
                            "message.habitrain_core.sin_greed.absorb_new",
                            other.getHoverName().getString(),
                            collectedTypeIds.size(),
                            Math.max(1, targetCount)
                    ),
                    true
            );
        } else {
            self.displayClientMessage(
                    Component.translatable(
                            "message.habitrain_core.sin_greed.absorb_dup",
                            other.getHoverName().getString(),
                            collectedTypeIds.size(),
                            Math.max(1, targetCount)
                    ),
                    true
            );
        }

        // The exact item now exists in pouch storage; remove it from the offered hand.
        if (fresh) other.shrink(1);
        checkAndTriggerWin(self);
        return true;
    }

    public void checkAndTriggerWin(ServerPlayer self) {
        if (self == null || collectionComplete || !GreedEconomy.isActive(self)) return;
        if (targetCount <= 0) return;
        // The threshold remains fixed for this round.
        if (collectedTypeIds.size() < targetCount) return;
        collectionComplete = true;
        saveSnapshotForCurrentPlayer();
        KEY.sync(self);
        if (!(self.level() instanceof ServerLevel level)) return;
        self.displayClientMessage(
                Component.translatable("message.habitrain_core.sin_greed.win"),
                false
        );
        HabiTrainCore.LOGGER.info("[Greed] collection complete {} ({}/{})",
                self.getGameProfile().getName(), collectedTypeIds.size(), targetCount);
        SinVictoryHooks.triggerGreedWin(level, self);
    }

    @Override
    public void serverTick() {
        if (!(player instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;
        if (!GreedEconomy.isActive(sp) || collectionComplete) return;

        boolean isGreed = false;
        try {
            if (HabiRoles.isHabiRole(sp, SevenSins.GREED)) {
                isGreed = true;
            }
        } catch (Throwable ignored) {
        }

        if (!isGreed) return;

        if (!pouchGiven && targetCount > 0) {
            givePouch(sp);
        }
        if (targetCount <= 0 && pouchGiven) {
            // rehydrate target if NBT missed it
            targetCount = computeTarget(level);
        }

        // Vanilla bundle UI inserts only update BUNDLE_CONTENTS and offers no
        // insertion event, so the win counter must be polled from the physical
        // pouch — but not every tick: scan inventory and reconcile every 5 ticks.
        if (lastPouchResyncTick < 0 || level.getGameTime() - lastPouchResyncTick >= 5) {
            lastPouchResyncTick = level.getGameTime();
            ItemStack pouch = findOwnPouch(sp);
            if (pouch.isEmpty() && targetCount > 0) {
                givePouch(sp);
                pouch = findOwnPouch(sp);
            }
            if (!pouch.isEmpty()) {
                resyncFromPhysicalPouch(sp, pouch);
            }
        }

        // Periodic progress HUD every 5s
        if (level.getGameTime() % 100L == 0L && targetCount > 0) {
            sp.displayClientMessage(
                    Component.translatable(
                            "message.habitrain_core.sin_greed.progress",
                            collectedTypeIds.size(),
                            targetCount
                    ),
                    true
            );
        }

        checkAndTriggerWin(sp);
    }

    /**
     * Rebuild collection from the bound pouch's real vanilla bundle contents.
     * This is what makes "put stolen items into the bag via inventory UI" count toward win.
     */
    private void resyncFromPhysicalPouch(ServerPlayer self) {
        if (self == null || collectionComplete) return;
        ItemStack pouch = findOwnPouch(self);
        if (pouch.isEmpty()) return;
        resyncFromPhysicalPouch(self, pouch);
    }

    private void resyncFromPhysicalPouch(ServerPlayer self, ItemStack pouch) {
        if (self == null || collectionComplete || pouch == null || pouch.isEmpty()) return;

        List<ItemStack> ledger = GreedPouchItem.getLedgerItems(pouch, self.registryAccess());
        List<ItemStack> actualVisible = GreedPouchItem.getBundleItems(pouch);

        // Migration/crash recovery: if the component lost its list but the bound item
        // still has the complete backup, restore from that backup. A normal player
        // removal cannot enter this branch because the component still has its prior list.
        if (storedItems.isEmpty() && !ledger.isEmpty() && actualVisible.isEmpty()) {
            storedItems.addAll(ledger.stream().map(ItemStack::copy).toList());
            rebuildCollectedTypes();
            GreedPouchItem.setStoredItems(pouch, storedItems, self.registryAccess());
            saveSnapshotForCurrentPlayer();
            KEY.sync(self);
            return;
        }

        // The component is normally authoritative. The ledger is a crash/migration fallback
        // and, unlike the vanilla bundle, contains entries hidden by the weight limit.
        Map<String, ItemStack> previous = new LinkedHashMap<>();
        for (ItemStack stack : storedItems) addStoredById(previous, stack);
        for (ItemStack stack : ledger) addStoredById(previous, stack);
        if (previous.isEmpty() && actualVisible.isEmpty()) return;

        Set<String> actualVisibleIds = itemIds(actualVisible);
        List<ItemStack> expectedVisible = GreedPouchItem.getDisplayableItems(
                new ArrayList<>(previous.values()));

        Map<String, ItemStack> nextStoredById = new LinkedHashMap<>(previous);
        // Only a previously displayable entry can prove removal. Capacity overflow must stay.
        for (String expectedId : itemIds(expectedVisible)) {
            if (!actualVisibleIds.contains(expectedId)) {
                nextStoredById.remove(expectedId);
            }
        }
        // Vanilla inventory UI writes newly inserted entries only to BUNDLE_CONTENTS.
        for (ItemStack stack : actualVisible) addStoredById(nextStoredById, stack);

        int before = collectedTypeIds.size();
        Set<String> next = new HashSet<>(nextStoredById.keySet());
        List<ItemStack> nextStored = new ArrayList<>(nextStoredById.values());

        // Detect newly added kinds vs previous set for feedback.
        Set<String> newly = new HashSet<>(next);
        newly.removeAll(collectedTypeIds);

        boolean changed = !next.equals(collectedTypeIds);
        if (!changed) return;

        collectedTypeIds.clear();
        collectedTypeIds.addAll(next);
        storedItems.clear();
        storedItems.addAll(nextStored);
        // Preserve actual vanilla stack counts/order while promoting ledger overflow
        // into capacity opened by a removed visible entry.
        GreedPouchItem.setCustomDataBackup(pouch, storedItems, self.registryAccess());
        GreedPouchItem.fillBundleFromLedger(pouch, storedItems);
        saveSnapshotForCurrentPlayer();
        KEY.sync(self);

        if (!newly.isEmpty()) {
            for (String idStr : newly) {
                ResourceLocation rid = ResourceLocation.tryParse(idStr);
                String label = idStr;
                if (rid != null) {
                    try {
                        label = BuiltInRegistries.ITEM.get(rid).getDefaultInstance()
                                .getHoverName().getString();
                    } catch (Throwable ignored) {
                    }
                }
                self.displayClientMessage(
                        Component.translatable(
                                "message.habitrain_core.sin_greed.absorb_new",
                                label,
                                collectedTypeIds.size(),
                                Math.max(1, targetCount)
                        ),
                        true
                );
            }
            HabiTrainCore.LOGGER.info("[Greed] {} pouch resync {} -> {} kinds (new={})",
                    self.getGameProfile().getName(), before, collectedTypeIds.size(), newly.size());
        }
    }

    private static void addStoredById(Map<String, ItemStack> target, ItemStack stack) {
        if (!GreedPouchItem.canStore(stack)) return;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (id != null) target.putIfAbsent(id.toString(), stack.copyWithCount(1));
    }

    private static Set<String> itemIds(List<ItemStack> stacks) {
        Set<String> ids = new HashSet<>();
        if (stacks == null) return ids;
        for (ItemStack stack : stacks) {
            if (stack == null || stack.isEmpty() || GreedPouchItem.isGreedPouch(stack)) continue;
            ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            if (id != null) ids.add(id.toString());
        }
        return ids;
    }

    private static ItemStack findOwnPouch(ServerPlayer self) {
        for (int i = 0; i < self.getInventory().getContainerSize(); i++) {
            ItemStack stack = self.getInventory().getItem(i);
            if (GreedPouchItem.isBoundPouchOf(self, stack)) {
                return stack;
            }
        }
        try {
            ItemStack cursor = self.containerMenu != null ? self.containerMenu.getCarried() : ItemStack.EMPTY;
            if (GreedPouchItem.isBoundPouchOf(self, cursor)) return cursor;
        } catch (Throwable ignored) {
        }
        return ItemStack.EMPTY;
    }

    /**
     * Ensures the player holds exactly one copy of their bound pouch after death/drop loops finish.
     */
    public static void ensureSingleBoundPouch(ServerPlayer self, ItemStack backupCopy, int preferredSlot) {
        if (self == null || backupCopy == null || backupCopy.isEmpty()) return;
        if (!GreedPouchItem.isBoundPouchOf(self, backupCopy)) return;
        var inv = self.getInventory();
        int foundCount = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (GreedPouchItem.isBoundPouchOf(self, s)) {
                foundCount++;
                if (foundCount > 1) {
                    inv.setItem(i, ItemStack.EMPTY);
                }
            }
        }
        if (foundCount == 0) {
            ItemStack restored = backupCopy.copy();
            if (preferredSlot >= 0 && preferredSlot < inv.getContainerSize() && inv.getItem(preferredSlot).isEmpty()) {
                inv.setItem(preferredSlot, restored);
            } else if (!inv.add(restored)) {
                ItemStack displaced = inv.getItem(0);
                if (!displaced.isEmpty()) {
                    self.drop(displaced, false, false);
                }
                inv.setItem(0, restored);
            }
            inv.setChanged();
        }
    }

    @Override
    public void writeToSyncNbt(@NotNull CompoundTag tag, HolderLookup.Provider registryLookup) {
        tag.putInt("Target", targetCount);
        tag.putBoolean("PouchGiven", pouchGiven);
        tag.putBoolean("Complete", collectionComplete);
        ListTag list = new ListTag();
        for (ItemStack stack : storedItems) {
            if (stack != null && !stack.isEmpty()) {
                list.add(stack.save(registryLookup));
            }
        }
        tag.put("StoredItems", list);
    }

    @Override
    public void readFromSyncNbt(@NotNull CompoundTag tag, HolderLookup.Provider registryLookup) {
        targetCount = tag.getInt("Target");
        pouchGiven = tag.getBoolean("PouchGiven");
        collectionComplete = tag.getBoolean("Complete");
        collectedTypeIds.clear();
        storedItems.clear();
        ListTag list = tag.getList("StoredItems", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            ItemStack parsed = ItemStack.parseOptional(registryLookup, list.getCompound(i));
            if (!parsed.isEmpty() && !GreedPouchItem.isGreedPouch(parsed)) {
                storedItems.add(parsed.copyWithCount(1));
            }
        }
        rebuildCollectedTypes();
    }

    @Override
    public void writeToNbt(@NotNull CompoundTag tag, HolderLookup.Provider registryLookup) {
        // 局内 StoredItems 不得进入 playerdata；同步仍走 writeToSyncNbt。
    }

    @Override
    public void readFromNbt(@NotNull CompoundTag tag, HolderLookup.Provider registryLookup) {
        // 忽略旧版残留；JOIN/init 会 clear 后再按本局角色初始化。
    }

    private void rebuildCollectedTypes() {
        collectedTypeIds.clear();
        for (ItemStack stack : storedItems) {
            if (!GreedPouchItem.canStore(stack)) continue;
            ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            if (id != null) collectedTypeIds.add(id.toString());
        }
    }

}

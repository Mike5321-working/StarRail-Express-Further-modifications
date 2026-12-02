package com.habitrain.core.game.sre.role.shop;

import com.habitrain.core.HabiTrainCore;
import com.habitrain.core.game.sre.role.HabiRoundSession;
import io.wifi.starrailexpress.api.RoleComponent;
import io.wifi.starrailexpress.cca.SREGameWorldComponent;
import io.wifi.starrailexpress.cca.SREPlayerShopComponent;
import io.wifi.starrailexpress.game.GameUtils;
import io.wifi.starrailexpress.game.ShopContent;
import io.wifi.starrailexpress.util.ShopEntry;
import net.minecraft.ChatFormatting;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;
import org.ladysnake.cca.api.v3.component.ComponentKey;
import org.ladysnake.cca.api.v3.component.ComponentRegistry;
import org.ladysnake.cca.api.v3.component.tick.ServerTickingComponent;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Target-side, owner-only round state. Never modifies upstream discounts. */
public final class AppleShopComponent implements RoleComponent, ServerTickingComponent {
    public static final ComponentKey<AppleShopComponent> KEY = ComponentRegistry.getOrCreate(
            HabiTrainCore.id("apple_shop"), AppleShopComponent.class);

    private final Player player;
    private final ApplePriceState<AppleShopSignature> state = new ApplePriceState<>();
    private int shopSize;
    private int purchaseIndex = -1;
    private ApplePriceState.Quote<AppleShopSignature> purchaseQuote;
    private boolean frameOnlySync;
    private @Nullable String activeRoundId;

    public AppleShopComponent(Player player) { this.player = player; }
    @Override public Player getPlayer() { return player; }
    @Override public boolean shouldSyncWith(ServerPlayer recipient) { return player == recipient; }
    @Override public void init() { clear(); }

    public void apply(String role, List<ShopEntry> entries,
                      Map<Integer, ApplePriceState.Quote<AppleShopSignature>> quotes) {
        shopSize = entries.size();
        long now = player.level().getGameTime();
        state.applyWithSecret(role, now + SnakeFruitPricePolicy.DURATION_TICKS,
                player.getRandom().nextLong(), player.getRandom().nextLong() | 1L,
                player.getRandom().nextLong(), false, quotes);
        state.advanceSyncedFrame(now);
        saveSnapshotForCurrentPlayer();
        sync();
    }

    public ApplePriceState.Offer<AppleShopSignature> offer(int index, ShopEntry entry, int basePrice) {
        if (state.isEmpty()) return null;
        var game = SREGameWorldComponent.KEY.get(player.level());
        var role = game.getRole(player);
        if (!game.isRunning() || role == null) return null;
        return state.offer(role.identifier().toString(), index, AppleShopSignature.of(entry, basePrice),
                player.level().getGameTime());
    }

    public ApplePriceState.Quote<AppleShopSignature> quote(int index, ShopEntry entry) {
        return quote(index, entry, entry.price());
    }

    public ApplePriceState.Quote<AppleShopSignature> quote(int index, ShopEntry entry, int basePrice) {
        var offer = offer(index, entry, basePrice);
        return offer == null ? null : offer.quote();
    }

    public static int effectivePrice(Player player, int index, ShopEntry entry, int normalPrice) {
        if (player == null) return normalPrice;
        var component = KEY.get(player);
        if (component.purchaseIndex == index && component.purchaseQuote != null
                && component.purchaseQuote.signature().equals(AppleShopSignature.of(entry))) {
            return component.purchaseQuote.price();
        }
        var quote = component.quote(index, entry);
        return quote == null ? normalPrice : quote.price();
    }

    /** Prevent the old index-only packet from silently charging a newly jumped price. */
    public boolean canPurchase(int index) {
        if (purchaseQuote != null && purchaseIndex == index) return true;
        var entries = currentEntries();
        if (entries == null || index < 0 || index >= entries.size()
                || quote(index, entries.get(index)) == null) return true;
        rejectQuote();
        return false;
    }

    public void buy(int index, long revision, int frame) {
        if (!(player instanceof ServerPlayer) || purchaseQuote != null) return;
        var entries = currentEntries();
        if (entries == null || !matchesShop(entries) || index < 0 || index >= entries.size()) {
            rejectQuote();
            return;
        }
        long now = player.level().getGameTime();
        if (state.settle(now)) {
            saveSnapshotForCurrentPlayer();
            sync();
        }
        var quote = state.purchaseQuote(state.role(), index, AppleShopSignature.of(entries.get(index)),
                now, revision, frame);
        if (quote == null) {
            rejectQuote();
            return;
        }
        purchaseIndex = index;
        purchaseQuote = quote;
        try {
            SREPlayerShopComponent.KEY.get(player).tryBuy(index);
        } finally {
            purchaseQuote = null;
            purchaseIndex = -1;
        }
    }

    private void rejectQuote() {
        player.displayClientMessage(Component.translatable("message.habitrain_core.snake_fruit.quote_expired")
                .withStyle(ChatFormatting.RED), true);
        sync();
    }

    private List<ShopEntry> currentEntries() {
        var game = SREGameWorldComponent.KEY.get(player.level());
        var role = game.getRole(player);
        return game.isRunning() && GameUtils.isPlayerAliveAndSurvival(player) && role != null
                && state.active(role.identifier().toString()) ? ShopContent.getShopEntries(role.identifier()) : null;
    }

    private boolean matchesShop(List<ShopEntry> entries) {
        if (entries.size() != shopSize) return false;
        for (var e : state.quotes().entrySet()) {
            int idx = e.getKey();
            if (idx < 0 || idx >= entries.size() || !e.getValue().signature().matches(entries.get(idx))) {
                return false;
            }
        }
        return true;
    }

    @Override public void clear() {
        clearPlayerSnapshots(player == null ? null : player.getUUID());
        clearLocalOnly();
    }

    private void clearLocalOnly() {
        boolean hadState = !state.isEmpty() || shopSize != 0 || activeRoundId != null;
        if (!hadState) return;
        state.clear();
        shopSize = 0;
        activeRoundId = null;
        sync();
    }

    /**
     * Same-round reconnect recovery: restores active/settled red-apple quotes when the player
     * rejoins the same running round alive with the same role and matching shop signatures.
     * Role change, death/elimination, or shop mismatch discards the quote.
     */
    public void restoreOnReconnect(ServerPlayer sp, @Nullable String roundId) {
        if (sp == null || !(sp.level() instanceof ServerLevel level)) {
            return;
        }
        String effectiveRound = (roundId != null && !roundId.isBlank())
                ? roundId
                : HabiRoundSession.currentRoundId(level);
        var game = SREGameWorldComponent.KEY.get(level);
        var role = game != null ? game.getRole(sp) : null;
        boolean eligible = game != null && game.isRunning()
                && !sp.isSpectator() && isAliveAndSurvivalSafe(sp) && role != null;
        String currentRole = role != null ? role.identifier().toString() : null;
        List<ShopEntry> entries = eligible ? ShopContent.getShopEntries(role.identifier()) : null;
        int restoredSize = AppleShopReconnectStore.restore(
                level.dimension(), effectiveRound, sp.getUUID(), currentRole, eligible, entries,
                level.getGameTime(), state);
        if (restoredSize > 0) {
            activeRoundId = effectiveRound;
            shopSize = restoredSize;
            sync();
        } else {
            clearLocalOnly();
        }
    }

    private void saveSnapshotForCurrentPlayer() {
        if (player == null || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        String roundId = activeRoundId != null ? activeRoundId : HabiRoundSession.currentRoundId(level);
        if (roundId != null) {
            activeRoundId = roundId;
            AppleShopReconnectStore.save(level.dimension(), roundId, player.getUUID(), state, shopSize);
        }
    }

    private static boolean isAliveAndSurvivalSafe(ServerPlayer sp) {
        try {
            return GameUtils.isPlayerAliveAndSurvival(sp);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void clearPlayerSnapshots(@Nullable UUID playerId) {
        AppleShopReconnectStore.clearPlayer(playerId);
    }

    public static void resetRound(@Nullable ResourceKey<Level> dimension) {
        AppleShopReconnectStore.resetRound(dimension);
    }

    public static void clearRuntimeState() {
        AppleShopReconnectStore.clearAll();
    }

    private void sync() {
        if (player != null && player.level() != null && !player.level().isClientSide) KEY.sync(player);
    }

    private void syncFrameOnly() {
        if (player == null || player.level() == null || player.level().isClientSide) return;
        frameOnlySync = true;
        try {
            KEY.sync(player);
        } finally {
            frameOnlySync = false;
        }
    }

    @Override public void serverTick() {
        if (state.isEmpty()) return;
        var entries = currentEntries();
        if (entries == null || !matchesShop(entries)) {
            clear();
            return;
        }
        long now = player.level().getGameTime();
        if (state.settle(now)) {
            saveSnapshotForCurrentPlayer();
            sync();
            player.displayClientMessage(Component.translatable("message.habitrain_core.snake_fruit.settled"), true);
        } else if (state.advanceSyncedFrame(now)) {
            saveSnapshotForCurrentPlayer();
            syncFrameOnly();
        }
    }

    @Override public void writeToSyncNbt(CompoundTag tag, HolderLookup.Provider registries) {
        if (frameOnlySync && !state.isEmpty() && !state.settled()) {
            tag.putBoolean("frameOnly", true);
            tag.putLong("revision", state.revision());
            tag.putLong("seed", state.clientSeed());
            tag.putInt("frame", state.syncedFrame());
            return;
        }
        AppleShopStateCodec.write(state, shopSize, tag, registries);
    }

    @Override public void readFromSyncNbt(CompoundTag tag, HolderLookup.Provider registries) {
        if (tag.getBoolean("frameOnly")) {
            state.applyClientFrame(tag.getLong("revision"), tag.getLong("seed"), tag.getInt("frame"));
            return;
        }
        shopSize = AppleShopStateCodec.read(state, tag, registries);
    }

    @Override public void writeToNbt(CompoundTag tag, HolderLookup.Provider registries) { }
    @Override public void readFromNbt(CompoundTag tag, HolderLookup.Provider registries) { }
}

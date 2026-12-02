package com.habitrain.core.game.sre.modifier.virtue;

import com.habitrain.core.HabiTrainCore;
import com.habitrain.core.game.sre.modifier.HabiModifiers;
import com.habitrain.core.network.TemperanceStateSyncPayload;
import io.wifi.starrailexpress.cca.DynamicShopComponent;
import io.wifi.starrailexpress.event.OnGameEnd;
import io.wifi.starrailexpress.event.OnGameStarted;
import io.wifi.starrailexpress.util.ShopEntry;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.agmas.harpymodloader.component.WorldModifierComponent;
import org.agmas.harpymodloader.events.ModifierRemoved;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * 节制：同商店条目重复购买价 = max(原价×50%, 上次×90%)。
 * 叠价顺序：基础 → 节制 → DynamicShop。
 * 通过 {@link com.habitrain.core.game.sre.mixin.TemperanceShopMixin} 改写 tryBuy 扣费，
 * 并通过 {@link TemperanceStateSyncPayload} 向客户端同步条目级上次基础价。
 */
public final class TemperanceVirtue {
    public static final double FLOOR_OF_BASE = 0.5;
    public static final double DECAY_OF_LAST = 0.9;

    private TemperanceVirtue() {}

    private static boolean registered;

    public static void init() {
        if (registered) return;
        registered = true;

        ModifierRemoved.EVENT.register((player, mod) -> {
            if (mod == HabiModifiers.TEMPERANCE && player != null) {
                TemperancePurchaseState.clearPlayer(player.getUUID());
                if (player instanceof ServerPlayer sp) {
                    syncTo(sp);
                }
            }
        });
        OnGameStarted.EVENT.register(level -> {
            clearAll();
            if (level != null) {
                syncClearToServer(level.getServer());
            }
        });
        OnGameEnd.EVENT.register((level, game) -> {
            clearAll();
            if (level != null) {
                syncClearToServer(level.getServer());
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> clearAll());

        HabiTrainCore.LOGGER.info("[TemperanceVirtue] ModifierRemoved + round lifecycle clear + shop mixin quote ready");
    }

    public static boolean hasTemperance(Player player) {
        if (player == null || HabiModifiers.TEMPERANCE == null) return false;
        try {
            WorldModifierComponent wmc = WorldModifierComponent.getInstance(player);
            return wmc != null && wmc.isModifier(player, HabiModifiers.TEMPERANCE);
        } catch (Throwable t) {
            return false;
        }
    }

    public static ResourceLocation itemIdOf(ShopEntry entry) {
        if (entry == null) return null;
        ItemStack stack = entry.stack();
        if (stack == null || stack.isEmpty()) return null;
        return BuiltInRegistries.ITEM.getKey(stack.getItem());
    }

    public static String entryKeyOf(ShopEntry entry) {
        ResourceLocation id = itemIdOf(entry);
        if (entry == null || id == null) return null;
        return entryKeyOf(id, entry.price(), entry.type(), entry.currency(), entry.weight());
    }

    public static String entryKeyOf(ResourceLocation id, int price, Object type, Object currency, double weight) {
        if (id == null) return null;
        return id + "|" + price + "|" + type + "|" + currency + "|" + weight;
    }

    /**
     * Pure decay rule: first buy uses {@code basePrice}; subsequent buys use
     * {@code max(floor(basePrice * 0.5), floor(lastTemperedBase * 0.9))}.
     */
    public static int computeTemperedBase(int basePrice, @Nullable Integer lastTemperedBase) {
        if (basePrice < 0) return basePrice;
        if (lastTemperedBase == null) return basePrice;
        int floor = (int) Math.floor(basePrice * FLOOR_OF_BASE);
        int decayed = (int) Math.floor(lastTemperedBase * DECAY_OF_LAST);
        return Math.max(floor, decayed);
    }

    /**
     * Quote after temperance decay, before DynamicShop.
     * Uses authoritative server state on server side and synced entry-level state on client side.
     */
    public static int temperanceQuote(Player player, String entryKey, int basePrice) {
        if (basePrice < 0) return basePrice;
        if (player == null || entryKey == null || !hasTemperance(player)) return basePrice;
        boolean clientSide = player.level() != null && player.level().isClientSide();
        Integer last = clientSide
                ? TemperancePurchaseState.getClientLastPrice(entryKey)
                : TemperancePurchaseState.getLastPrice(player.getUUID(), entryKey);
        return computeTemperedBase(basePrice, last);
    }

    public static int temperanceQuote(Player player, ShopEntry entry) {
        if (entry == null) return 0;
        return temperanceQuote(player, entryKeyOf(entry), entry.price());
    }

    /**
     * Full stack: base → temperance → DynamicShop.effectivePrice(id, tempered).
     */
    public static int effectiveBuyPrice(Player player, ShopEntry entry) {
        if (entry == null) return 0;
        return effectiveBuyPrice(player, entry, entry.price());
    }

    /**
     * Full stack with an optional overridden display base price (e.g. client shop price override).
     */
    public static int effectiveBuyPrice(Player player, ShopEntry entry, int basePrice) {
        if (entry == null) return 0;
        ResourceLocation id = itemIdOf(entry);
        int tempered = temperanceQuote(player, entryKeyOf(entry), basePrice);
        try {
            DynamicShopComponent dyn = DynamicShopComponent.KEY.get(player);
            if (dyn != null && id != null) {
                return dyn.effectivePrice(id, tempered);
            }
        } catch (Throwable ignored) {
        }
        return tempered;
    }

    /**
     * After a successful purchase, record the pre-purchase tempered base price captured
     * BEFORE {@code entry.onBuy(player)} ran, then sync entry-level state to the client.
     */
    public static void onSuccessfulBuyWithTemperedBase(Player player, ShopEntry entry, int capturedTemperedBase) {
        if (player == null || entry == null || !hasTemperance(player)) return;
        ResourceLocation id = itemIdOf(entry);
        String entryKey = entryKeyOf(entry);
        if (id == null || entryKey == null) return;
        int recorded = capturedTemperedBase >= 0
                ? capturedTemperedBase
                : temperanceQuote(player, entryKey, entry.price());
        TemperancePurchaseState.recordPurchase(player.getUUID(), entryKey, recorded);
        if (player instanceof ServerPlayer sp) {
            syncTo(sp);
            HabiTrainCore.LOGGER.debug("[Temperance] {} bought {} temperedBase={}",
                    sp.getGameProfile().getName(), id, recorded);
        }
    }

    /**
     * Legacy entry point kept for compatibility when no pre-captured tempered base was passed.
     */
    public static void onSuccessfulBuy(Player player, ShopEntry entry, int ignoredPricePaid) {
        onSuccessfulBuyWithTemperedBase(player, entry, -1);
    }

    public static void syncTo(ServerPlayer player) {
        if (player == null || player.hasDisconnected()) return;
        try {
            Map<String, Integer> snapshot = TemperancePurchaseState.snapshotPlayer(player.getUUID());
            TemperanceStateSyncPayload.sendToPlayer(player, snapshot);
        } catch (Throwable t) {
            HabiTrainCore.LOGGER.debug("[Temperance] Failed to sync state to {}",
                    player.getGameProfile().getName(), t);
        }
    }

    private static void syncClearToServer(@Nullable MinecraftServer server) {
        if (server == null) return;
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            syncTo(sp);
        }
    }

    /** Clear all server state (game start/end/server stop). */
    public static void clearAll() {
        TemperancePurchaseState.clearAll();
    }
}

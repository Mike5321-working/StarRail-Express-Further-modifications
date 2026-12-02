package com.habitrain.core.game.sre.mode;

import com.habitrain.core.game.sre.rest.EliminatedRestAreaService;
import io.wifi.starrailexpress.cca.ExtraSlotComponent;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import com.habitrain.core.vote.OptionVoteManager;
import io.wifi.starrailexpress.cca.ParticipationComponent;
import io.wifi.starrailexpress.game.GameUtils;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 维修人员模式的服务端权威管理器。
 *
 * <p>维修员进入维修模式后：把自己标记为「不参与 SRE 对局」（{@link ParticipationComponent}），
 * 从而不计入人数统计、不进开局名单、不分配任务/角色；同时切换为创造模式以便修图。其锁定的
 * 地图将从 {@code ModeMapVoteOrchestrator} 的投票候选池中排除（见 {@link #isMapLocked}）；
 * 进入时还会删除维修员已投的票，并从进行中的地图投票候选里拿掉该图。
 *
 * <p>退出/断线/停服时恢复原参与状态与游戏模式，并释放对地图的锁。一张地图可被多位玩家同时
 * 锁定；当某地图不再有任何负责玩家时，它自动回到投票池。固定 SRE 上游是硬依赖；
 * 异常捕获用于运行时恢复，不能替代该依赖。</p>
 */
public final class RepairModeManager {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("habitrain_core|RepairModeManager");

    /** 玩家 UUID → 维修记录。 */
    private static final ConcurrentMap<UUID, RepairEntry> REPAIRS = new ConcurrentHashMap<>();

    /**
     * 对局开始/结束后待做「冒险 → 创造」切换的维修员：值为剩余步数
     * （{@link #REFRESH_TO_ADVENTURE}=下一 tick 切冒险，{@link #REFRESH_TO_CREATIVE}=再下一 tick 切回创造）。
     */
    private static final ConcurrentMap<UUID, Integer> GAME_MODE_REFRESH = new ConcurrentHashMap<>();
    private static final ConcurrentMap<UUID, Boolean> REFRESH_WAS_FLYING = new ConcurrentHashMap<>();
    /**
     * 待恢复的原背包与模式记录（覆盖两类场景：1. 对局期间在线退出维修，已立即收回创造权限但延后至安全大厅恢复原背包；
     * 2. 离线退出/停服期间退出维修，待下次登录立即收回创造并在安全大厅恢复原背包）。
     * 随世界数据目录持久化，跨服务器重启保留。
     */
    private static final ConcurrentMap<UUID, PendingRestoreRecord> PENDING_RESTORES = new ConcurrentHashMap<>();
    private static final Object PERSIST_LOCK = new Object();
    private static final String PENDING_STORE_FILENAME = "habitrain_repair_pending_restores.dat";
    private static final long MAX_PENDING_NBT_BYTES = 16L * 1024L * 1024L;
    private static volatile @Nullable Path pendingStorePath;
    private static volatile @Nullable HolderLookup.Provider pendingRegistries;
    private static final int REFRESH_TO_ADVENTURE = 2;
    private static final int REFRESH_TO_CREATIVE = 1;
    private static volatile boolean eventsRegistered = false;

    private RepairModeManager() {}

    /** 注册 SRE 对局开始/结束事件、服务器启停持久化与离线/跨局重连恢复。 */
    public static void registerEvents() {
        if (eventsRegistered) return;
        eventsRegistered = true;
        try {
            ServerLifecycleEvents.SERVER_STARTED.register(RepairModeManager::onServerStarted);
            io.wifi.starrailexpress.event.OnGameStarted.EVENT.register(level -> scheduleGameModeRefresh());
            io.wifi.starrailexpress.event.OnGameEnd.EVENT.register((level, game) -> scheduleGameModeRefresh());
            ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
                ServerPlayer player = handler.getPlayer();
                if (player == null) return;
                tryFlushPendingRestore(player, server);
            });
            ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
                savePendingRestores();
                GAME_MODE_REFRESH.clear();
                REFRESH_WAS_FLYING.clear();
                PENDING_RESTORES.clear();
                synchronized (PERSIST_LOCK) {
                    pendingStorePath = null;
                    pendingRegistries = null;
                }
            });
        } catch (Throwable t) {
            LOGGER.error("[RepairMode] failed to register game start/end events", t);
        }
    }

    static void onServerStarted(MinecraftServer server) {
        if (server == null) return;
        Path worldRoot = server.getWorldPath(LevelResource.ROOT);
        bindWorldStore(worldRoot, server.registryAccess());
    }

    static void bindWorldStore(@Nullable Path worldRoot, @Nullable HolderLookup.Provider registries) {
        synchronized (PERSIST_LOCK) {
            PENDING_RESTORES.clear();
            pendingRegistries = registries;
            pendingStorePath = worldRoot == null ? null : worldRoot.resolve("data").resolve(PENDING_STORE_FILENAME);
            loadPendingRestoresLocked();
        }
    }

    static void savePendingRestores() {
        synchronized (PERSIST_LOCK) {
            savePendingRestoresLocked();
        }
    }

    private static void savePendingRestoresLocked() {
        Path path = pendingStorePath;
        HolderLookup.Provider registries = pendingRegistries;
        if (path == null || registries == null) return;
        try {
            if (PENDING_RESTORES.isEmpty()) {
                Files.deleteIfExists(path);
                return;
            }
            Files.createDirectories(path.getParent());
            CompoundTag root = writePendingMapTag(PENDING_RESTORES, registries);
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            NbtIo.writeCompressed(root, tmp);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            LOGGER.error("[RepairMode] failed to persist pending repair restores to {}", path, t);
        }
    }

    private static void loadPendingRestoresLocked() {
        Path path = pendingStorePath;
        HolderLookup.Provider registries = pendingRegistries;
        if (path == null || registries == null || !Files.exists(path)) return;
        try {
            CompoundTag root = NbtIo.readCompressed(path, NbtAccounter.create(MAX_PENDING_NBT_BYTES));
            Map<UUID, PendingRestoreRecord> loaded = readPendingMapTag(root, registries);
            PENDING_RESTORES.putAll(loaded);
            if (!loaded.isEmpty()) {
                LOGGER.info("[RepairMode] loaded {} persisted pending repair restore(s)", loaded.size());
            }
        } catch (Throwable t) {
            LOGGER.error("[RepairMode] failed to load pending repair restores from {}", path, t);
        }
    }

    static CompoundTag writePendingMapTag(Map<UUID, PendingRestoreRecord> map, HolderLookup.Provider registries) {
        CompoundTag root = new CompoundTag();
        root.putInt("Version", 1);
        ListTag entries = new ListTag();
        for (Map.Entry<UUID, PendingRestoreRecord> entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            CompoundTag tag = entry.getValue().save(registries);
            tag.putUUID("PlayerId", entry.getKey());
            entries.add(tag);
        }
        root.put("Entries", entries);
        return root;
    }

    static Map<UUID, PendingRestoreRecord> readPendingMapTag(CompoundTag root, HolderLookup.Provider registries) {
        Map<UUID, PendingRestoreRecord> out = new LinkedHashMap<>();
        if (root == null) return out;
        ListTag entries = root.getList("Entries", Tag.TAG_COMPOUND);
        for (int i = 0; i < entries.size(); i++) {
            CompoundTag tag = entries.getCompound(i);
            if (!tag.hasUUID("PlayerId")) continue;
            UUID playerId = tag.getUUID("PlayerId");
            PendingRestoreRecord record = PendingRestoreRecord.load(tag, registries);
            if (record != null) {
                out.put(playerId, record);
            }
        }
        return out;
    }

    /** 给当前所有维修员排一次「冒险 → 创造」切换；在之后两个服务端 tick 内完成，避开 SRE 同 tick 的重置。 */
    public static void scheduleGameModeRefresh() {
        for (UUID uuid : REPAIRS.keySet()) {
            GAME_MODE_REFRESH.put(uuid, REFRESH_TO_ADVENTURE);
        }
    }

    /** 每个服务端 tick 推进一步待处理的切换，并在安全大厅阶段完成延后的原背包恢复（由 ModTickHandler 调用）。 */
    public static void tickGameModeRefresh(MinecraftServer server) {
        if (server == null) return;
        if (!GAME_MODE_REFRESH.isEmpty()) {
            for (UUID uuid : new ArrayList<>(GAME_MODE_REFRESH.keySet())) {
                Integer step = GAME_MODE_REFRESH.get(uuid);
                ServerPlayer player = server.getPlayerList().getPlayer(uuid);
                // 期间已退出维修模式或离线：exit 已恢复原模式，不再干预
                if (step == null || player == null || !isRepairer(uuid)) {
                    GAME_MODE_REFRESH.remove(uuid);
                    REFRESH_WAS_FLYING.remove(uuid);
                    continue;
                }
                try {
                    if (step == REFRESH_TO_ADVENTURE) {
                        boolean wasFlying = player.getAbilities().flying;
                        REFRESH_WAS_FLYING.put(uuid, wasFlying);
                        player.setGameMode(GameType.ADVENTURE);
                        if (wasFlying) {
                            player.getAbilities().mayfly = true;
                            player.getAbilities().flying = true;
                            player.onUpdateAbilities();
                        }
                        GAME_MODE_REFRESH.put(uuid, REFRESH_TO_CREATIVE);
                    } else {
                        GAME_MODE_REFRESH.remove(uuid);
                        boolean wasFlying = Boolean.TRUE.equals(REFRESH_WAS_FLYING.remove(uuid));
                        player.setGameMode(GameType.CREATIVE);
                        if (wasFlying) {
                            player.getAbilities().mayfly = true;
                            player.getAbilities().flying = true;
                            player.onUpdateAbilities();
                        }
                    }
                } catch (Throwable t) {
                    GAME_MODE_REFRESH.remove(uuid);
                    REFRESH_WAS_FLYING.remove(uuid);
                    LOGGER.warn("[RepairMode] game mode refresh failed for {}", uuid, t);
                    try {
                        player.setGameMode(GameType.CREATIVE);
                    } catch (Throwable ignored) {
                        // 已记录上面的失败
                    }
                }
            }
        }
        tickPendingRestores(server);
    }

    private static void tickPendingRestores(MinecraftServer server) {
        if (PENDING_RESTORES.isEmpty()) return;
        if (SREGameModeBase.isAnySreGameStartingOrRunning(server)) return;
        for (UUID uuid : new ArrayList<>(PENDING_RESTORES.keySet())) {
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player != null) {
                tryFlushPendingRestore(player, server);
            }
        }
    }

    /** 单个维修记录：玩家名、锁定地图、进入前的参与状态、游戏模式与背包快照。 */
    private static final class RepairEntry {
        final String playerName;
        final String mapId;
        final boolean priorParticipating;
        final GameType priorGameType;
        final ResourceKey<Level> participationDimension;
        final long lockedAtMs;
        final InventorySnapshot inventorySnapshot;

        RepairEntry(String playerName, String mapId, boolean priorParticipating, GameType priorGameType,
                    ResourceKey<Level> participationDimension, InventorySnapshot inventorySnapshot) {
            this.playerName = playerName;
            this.mapId = mapId;
            this.priorParticipating = priorParticipating;
            this.priorGameType = priorGameType;
            this.participationDimension = participationDimension;
            this.lockedAtMs = System.currentTimeMillis();
            this.inventorySnapshot = inventorySnapshot;
        }
    }

    static final class PendingRestoreRecord {
        final GameType priorGameType;
        final boolean needsCreativeRevoke;
        final InventorySnapshot inventorySnapshot;

        PendingRestoreRecord(GameType priorGameType, boolean needsCreativeRevoke, InventorySnapshot inventorySnapshot) {
            this.priorGameType = sanitizeTargetGameType(priorGameType);
            this.needsCreativeRevoke = needsCreativeRevoke;
            this.inventorySnapshot = inventorySnapshot;
        }

        PendingRestoreRecord withCreativeRevoked() {
            return new PendingRestoreRecord(priorGameType, false, inventorySnapshot);
        }

        CompoundTag save(HolderLookup.Provider registries) {
            CompoundTag tag = new CompoundTag();
            tag.putString("PriorGameType", priorGameType.getName());
            tag.putBoolean("NeedsCreativeRevoke", needsCreativeRevoke);
            if (inventorySnapshot != null) {
                tag.put("Snapshot", inventorySnapshot.save(registries));
            }
            return tag;
        }

        static @Nullable PendingRestoreRecord load(CompoundTag tag, HolderLookup.Provider registries) {
            if (tag == null) return null;
            GameType prior = sanitizeTargetGameType(GameType.byName(tag.getString("PriorGameType"), GameType.ADVENTURE));
            boolean needsRevoke = tag.getBoolean("NeedsCreativeRevoke");
            InventorySnapshot snapshot = tag.contains("Snapshot", Tag.TAG_COMPOUND)
                    ? InventorySnapshot.load(tag.getCompound("Snapshot"), registries)
                    : null;
            return new PendingRestoreRecord(prior, needsRevoke, snapshot);
        }
    }

    static final class InventorySnapshot {
        final List<ItemStack> items;
        final List<ItemStack> armor;
        final List<ItemStack> offhand;
        final Map<ResourceLocation, ItemStack> extraSlots;
        final ItemStack carried;
        final List<MobEffectInstance> effects;

        InventorySnapshot(List<ItemStack> items, List<ItemStack> armor, List<ItemStack> offhand,
                          Map<ResourceLocation, ItemStack> extraSlots, ItemStack carried, List<MobEffectInstance> effects) {
            this.items = items;
            this.armor = armor;
            this.offhand = offhand;
            this.extraSlots = extraSlots;
            this.carried = carried;
            this.effects = effects;
        }

        static InventorySnapshot captureAndClear(ServerPlayer player) {
            Inventory inv = player.getInventory();
            List<ItemStack> items = new ArrayList<>(inv.items.size());
            for (ItemStack s : inv.items) {
                items.add(s == null ? ItemStack.EMPTY : s.copy());
            }
            List<ItemStack> armor = new ArrayList<>(inv.armor.size());
            for (ItemStack s : inv.armor) {
                armor.add(s == null ? ItemStack.EMPTY : s.copy());
            }
            List<ItemStack> offhand = new ArrayList<>(inv.offhand.size());
            for (ItemStack s : inv.offhand) {
                offhand.add(s == null ? ItemStack.EMPTY : s.copy());
            }
            Map<ResourceLocation, ItemStack> extra = new LinkedHashMap<>();
            ExtraSlotComponent extraComponent = ExtraSlotComponent.KEY.get(player);
            extraComponent.SLOTS.forEach((key, stack) -> {
                if (key != null && stack != null && !stack.isEmpty()) extra.put(key, stack.copy());
            });
            extraComponent.clear();
            ItemStack carried = player.containerMenu != null && !player.containerMenu.getCarried().isEmpty()
                    ? player.containerMenu.getCarried().copy()
                    : ItemStack.EMPTY;
            List<MobEffectInstance> effects = new ArrayList<>();
            for (MobEffectInstance effect : player.getActiveEffects()) {
                if (effect != null) {
                    effects.add(new MobEffectInstance(effect));
                }
            }
            if (player.containerMenu != null) {
                player.containerMenu.setCarried(ItemStack.EMPTY);
            }
            inv.clearContent();
            player.removeAllEffects();
            player.inventoryMenu.broadcastChanges();
            return new InventorySnapshot(items, armor, offhand, extra, carried, effects);
        }

        /** Restores items, extra slots, carried stack, and effects unconditionally (caller checks lobby safety). */
        void applyToPlayer(ServerPlayer player) {
            clearPlayerInventoryAndEffects(player);
            Inventory inv = player.getInventory();
            for (int i = 0; i < Math.min(items.size(), inv.items.size()); i++) {
                inv.items.set(i, items.get(i).copy());
            }
            for (int i = 0; i < Math.min(armor.size(), inv.armor.size()); i++) {
                inv.armor.set(i, armor.get(i).copy());
            }
            for (int i = 0; i < Math.min(offhand.size(), inv.offhand.size()); i++) {
                inv.offhand.set(i, offhand.get(i).copy());
            }
            ExtraSlotComponent extraComponent = ExtraSlotComponent.KEY.get(player);
            extraSlots.forEach((key, stack) -> extraComponent.setItem(key, stack.copy()));
            if (player.containerMenu != null && !carried.isEmpty()) {
                player.containerMenu.setCarried(carried.copy());
            }
            for (MobEffectInstance effect : effects) {
                player.addEffect(new MobEffectInstance(effect));
            }
            player.inventoryMenu.broadcastChanges();
        }

        CompoundTag save(HolderLookup.Provider registries) {
            CompoundTag tag = new CompoundTag();
            tag.putInt("ItemsSize", items.size());
            tag.put("Items", saveSlotList(items, registries));
            tag.putInt("ArmorSize", armor.size());
            tag.put("Armor", saveSlotList(armor, registries));
            tag.putInt("OffhandSize", offhand.size());
            tag.put("Offhand", saveSlotList(offhand, registries));
            ListTag extraList = new ListTag();
            extraSlots.forEach((key, stack) -> {
                if (key != null && stack != null && !stack.isEmpty()) {
                    CompoundTag entry = new CompoundTag();
                    entry.putString("Key", key.toString());
                    entry.put("Item", stack.save(registries));
                    extraList.add(entry);
                }
            });
            tag.put("ExtraSlots", extraList);
            if (carried != null && !carried.isEmpty()) {
                tag.put("Carried", carried.save(registries));
            }
            ListTag effectList = new ListTag();
            for (MobEffectInstance effect : effects) {
                if (effect != null) {
                    effectList.add(effect.save());
                }
            }
            tag.put("Effects", effectList);
            return tag;
        }

        static InventorySnapshot load(CompoundTag tag, HolderLookup.Provider registries) {
            List<ItemStack> items = loadSlotList(tag.getList("Items", Tag.TAG_COMPOUND),
                    Math.max(36, tag.getInt("ItemsSize")), registries);
            List<ItemStack> armor = loadSlotList(tag.getList("Armor", Tag.TAG_COMPOUND),
                    Math.max(4, tag.getInt("ArmorSize")), registries);
            List<ItemStack> offhand = loadSlotList(tag.getList("Offhand", Tag.TAG_COMPOUND),
                    Math.max(1, tag.getInt("OffhandSize")), registries);
            Map<ResourceLocation, ItemStack> extra = new LinkedHashMap<>();
            ListTag extraList = tag.getList("ExtraSlots", Tag.TAG_COMPOUND);
            for (int i = 0; i < extraList.size(); i++) {
                CompoundTag entry = extraList.getCompound(i);
                ResourceLocation key = ResourceLocation.tryParse(entry.getString("Key"));
                if (key != null && entry.contains("Item", Tag.TAG_COMPOUND)) {
                    ItemStack parsed = ItemStack.parseOptional(registries, entry.getCompound("Item"));
                    if (!parsed.isEmpty()) {
                        extra.put(key, parsed);
                    }
                }
            }
            ItemStack carried = tag.contains("Carried", Tag.TAG_COMPOUND)
                    ? ItemStack.parseOptional(registries, tag.getCompound("Carried"))
                    : ItemStack.EMPTY;
            List<MobEffectInstance> effects = new ArrayList<>();
            ListTag effectList = tag.getList("Effects", Tag.TAG_COMPOUND);
            for (int i = 0; i < effectList.size(); i++) {
                MobEffectInstance effect = MobEffectInstance.load(effectList.getCompound(i));
                if (effect != null) {
                    effects.add(effect);
                }
            }
            return new InventorySnapshot(items, armor, offhand, extra, carried, effects);
        }

        private static ListTag saveSlotList(List<ItemStack> stacks, HolderLookup.Provider registries) {
            ListTag list = new ListTag();
            for (int i = 0; i < stacks.size(); i++) {
                ItemStack stack = stacks.get(i);
                if (stack != null && !stack.isEmpty()) {
                    CompoundTag entry = new CompoundTag();
                    entry.putInt("Slot", i);
                    entry.put("Item", stack.save(registries));
                    list.add(entry);
                }
            }
            return list;
        }

        private static List<ItemStack> loadSlotList(ListTag list, int size, HolderLookup.Provider registries) {
            int bounded = Math.min(Math.max(size, 0), 256);
            List<ItemStack> result = new ArrayList<>(bounded);
            for (int i = 0; i < bounded; i++) {
                result.add(ItemStack.EMPTY);
            }
            for (int i = 0; i < list.size(); i++) {
                CompoundTag entry = list.getCompound(i);
                int slot = entry.getInt("Slot");
                if (slot >= 0 && slot < result.size() && entry.contains("Item", Tag.TAG_COMPOUND)) {
                    result.set(slot, ItemStack.parseOptional(registries, entry.getCompound("Item")));
                }
            }
            return result;
        }
    }

    private static GameType sanitizeTargetGameType(@Nullable GameType prior) {
        return (prior == null || prior == GameType.SPECTATOR || prior == GameType.CREATIVE)
                ? GameType.ADVENTURE
                : prior;
    }

    private static void clearPlayerInventoryAndEffects(ServerPlayer player) {
        if (player == null) return;
        try {
            if (player.containerMenu != null) {
                player.containerMenu.setCarried(ItemStack.EMPTY);
            }
            player.getInventory().clearContent();
            ExtraSlotComponent.KEY.get(player).clear();
            player.removeAllEffects();
            player.inventoryMenu.broadcastChanges();
        } catch (Throwable t) {
            LOGGER.debug("[RepairMode] clearPlayerInventoryAndEffects failed for {}: {}", player.getUUID(), t.toString());
        }
    }

    private static boolean canRestoreInventoryNow(ServerPlayer player, @Nullable MinecraftServer server) {
        if (player == null) return false;
        if (SREGameModeBase.isAnySreGameStartingOrRunning(server)) return false;
        if (player.isSpectator() || EliminatedRestAreaService.isResting(player) || isPlayerEliminatedSafe(player)) {
            return false;
        }
        return true;
    }

    /**
     * Applies any pending repair exit cleanup to {@code player}:
     * 1. If creative revocation was still pending (offline exit), immediately clears repair items and restores gameMode.
     * 2. Only restores and consumes the pre-repair inventory snapshot once in a safe lobby phase.
     */
    private static boolean tryFlushPendingRestore(ServerPlayer player, @Nullable MinecraftServer server) {
        if (player == null) return false;
        UUID uuid = player.getUUID();
        PendingRestoreRecord pending = PENDING_RESTORES.get(uuid);
        if (pending == null) return false;

        try {
            if (pending.needsCreativeRevoke) {
                clearPlayerInventoryAndEffects(player);
                player.setGameMode(pending.priorGameType);
                com.habitrain.core.network.RepairModeSyncPayload.sendToPlayer(player, false);
                pending = pending.withCreativeRevoked();
                PENDING_RESTORES.put(uuid, pending);
                savePendingRestores();
                LOGGER.info("[RepairMode] revoked creative & cleared repair inventory on join for {}", uuid);
            }

            if (!canRestoreInventoryNow(player, server)) {
                return false;
            }

            if (pending.inventorySnapshot != null) {
                pending.inventorySnapshot.applyToPlayer(player);
            }
            PENDING_RESTORES.remove(uuid, pending);
            savePendingRestores();
            LOGGER.info("[RepairMode] restored deferred pre-repair inventory in lobby for {}", uuid);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[RepairMode] tryFlushPendingRestore failed for {}", uuid, t);
            return false;
        }
    }

    /**
     * 玩家进入维修模式并锁定一张地图。
     * prior 读取 / setParticipating(false) / 创造模式任一步失败则整段 abort，不登记维修员。
     * （需 ServerPlayer，纯单测无法覆盖完整 enter 路径。）
     */
    public static boolean enter(ServerPlayer player, String mapId) {
        if (player == null || mapId == null || mapId.isBlank()) return false;
        UUID uuid = player.getUUID();
        if (REPAIRS.containsKey(uuid)) return false; // 已在维修模式

        ServerLevel level = player.serverLevel();
        if (level == null) return false;

        // 拒绝在对局进行中或处于已淘汰/观战/休息区状态时进入维修模式
        if (SREModeStartAdapter.isSreGameBlocking(level)
                || SREGameModeBase.isAnySreGameStartingOrRunning(player.getServer())
                || EliminatedRestAreaService.isResting(player)
                || player.isSpectator()
                || isPlayerEliminatedSafe(player)) {
            LOGGER.warn("[RepairMode] refused enter for {}: match active or player eliminated/spectating", uuid);
            return false;
        }

        boolean priorParticipating;
        try {
            ParticipationComponent participation = ParticipationComponent.KEY.get(level);
            priorParticipating = participation.isParticipating(uuid);
        } catch (Throwable t) {
            LOGGER.error("[RepairMode] read prior participating failed for {}; refuse enter", uuid, t);
            return false;
        }
        GameType rawPriorGameType = player.gameMode.getGameModeForPlayer();
        GameType priorGameType = (rawPriorGameType == null
                || rawPriorGameType == GameType.SPECTATOR
                || rawPriorGameType == GameType.CREATIVE)
                ? GameType.ADVENTURE
                : rawPriorGameType;

        // 豁免：标记不参与对局（不计入人数/开局/任务/角色）
        try {
            ParticipationComponent.KEY.get(level).setParticipating(uuid, false);
        } catch (Throwable t) {
            LOGGER.error("[RepairMode] setParticipating(false) failed for {}; refuse enter", uuid, t);
            return false;
        }

        // 如果玩家存在尚未消耗的大厅延后恢复记录，先恢复再截屏，避免用空背包覆盖原有快照
        if (PENDING_RESTORES.containsKey(uuid)) {
            if (!tryFlushPendingRestore(player, player.getServer())) {
                LOGGER.warn("[RepairMode] refused enter for {}: pending pre-repair inventory restore not yet flushed", uuid);
                return false;
            }
        }

        InventorySnapshot snapshot = InventorySnapshot.captureAndClear(player);

        // 创造模式便于修图；失败则恢复参与状态与背包，不登记维修员
        try {
            player.setGameMode(GameType.CREATIVE);
        } catch (Throwable t) {
            LOGGER.error("[RepairMode] setGameMode(CREATIVE) failed for {}; abort enter", uuid, t);
            try {
                snapshot.applyToPlayer(player);
            } catch (Throwable ignored) {
            }
            try {
                ParticipationComponent.KEY.get(level).setParticipating(uuid, priorParticipating);
            } catch (Throwable restore) {
                LOGGER.error("[RepairMode] restore participating after creative failure failed for {}",
                        uuid, restore);
            }
            return false;
        }

        REPAIRS.put(uuid, new RepairEntry(player.getGameProfile().getName(), mapId, priorParticipating,
                priorGameType, level.dimension(), snapshot));
        LOGGER.info("[RepairMode] {} entered repair mode, locking map={}", uuid, mapId);
        dropRepairerVoteAndLockedMap(player, mapId);
        // 同步到本机客户端：屏蔽开局黑场/转场与结尾动画
        com.habitrain.core.network.RepairModeSyncPayload.sendToPlayer(player, true);
        return true;
    }

    private static boolean isPlayerEliminatedSafe(ServerPlayer player) {
        try {
            return GameUtils.isPlayerEliminated(player);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 进维修后已投票作废，并把被锁图从进行中的地图投票候选里拿掉。 */
    private static void dropRepairerVoteAndLockedMap(ServerPlayer player, String mapId) {
        UUID uuid = player.getUUID();
        try {
            MinecraftServer server = player.getServer();
            if (server != null) {
                for (ServerLevel sl : server.getAllLevels()) {
                    OptionVoteManager.onVoterRemoved(sl, uuid);
                    OptionVoteManager.invalidateMapOption(sl, mapId);
                }
            } else if (player.serverLevel() != null) {
                OptionVoteManager.onVoterRemoved(player.serverLevel(), uuid);
                OptionVoteManager.invalidateMapOption(player.serverLevel(), mapId);
            }
        } catch (Throwable t) {
            LOGGER.warn("[RepairMode] failed to drop vote/map option for {} map={}", uuid, mapId, t);
        }
    }

    /** 玩家退出维修模式（cancel / remove 共用）。 */
    public static boolean exit(ServerPlayer player) {
        if (player == null) return false;
        return exit(player.getUUID(), player.serverLevel());
    }

    /** 按 UUID 退出（断线/停服时玩家可能不在线）。 */
    public static boolean exit(UUID uuid, ServerLevel level) {
        RepairEntry entry = REPAIRS.get(uuid);
        if (entry == null) return false;

        // 恢复原参与状态（不覆盖玩家原本的参与意愿）
        MinecraftServer server = level != null ? level.getServer() : null;
        if (!restoreParticipation(entry.participationDimension,
                key -> server == null ? null : server.getLevel(key),
                source -> ParticipationComponent.KEY.get(source).setParticipating(uuid, entry.priorParticipating))) {
            LOGGER.warn("[RepairMode] source world unavailable or restore failed for {}; retaining repair record dim={}",
                    uuid, entry.participationDimension.location());
            return false;
        }
        // 恢复原游戏模式与背包：
        // - 在线且处于安全大厅：立即清创造背包、切回原模式并恢复原背包快照；
        // - 在线但正处于对局中：立即收回创造权限并清维修所得，将原背包快照保留至安全大厅再恢复并持久化；
        // - 离线：登记为待恢复记录并持久化，跨重启保留至下次登录收回创造并在安全大厅恢复原背包。
        GameType safePriorGameType = sanitizeTargetGameType(entry.priorGameType);
        ServerPlayer online = server != null ? server.getPlayerList().getPlayer(uuid) : null;
        if (online != null) {
            try {
                clearPlayerInventoryAndEffects(online);
                online.setGameMode(safePriorGameType);
            } catch (Throwable t) {
                LOGGER.warn("[RepairMode] restore gameMode failed for {}", uuid, t);
                return false;
            }
            // 同步到本机客户端：恢复开局黑场/转场与结尾动画
            com.habitrain.core.network.RepairModeSyncPayload.sendToPlayer(online, false);
            if (canRestoreInventoryNow(online, server)) {
                if (entry.inventorySnapshot != null) {
                    try {
                        entry.inventorySnapshot.applyToPlayer(online);
                    } catch (Throwable t) {
                        LOGGER.warn("[RepairMode] immediate inventory restore failed for {}, deferring", uuid, t);
                        PENDING_RESTORES.put(uuid, new PendingRestoreRecord(safePriorGameType, false, entry.inventorySnapshot));
                        savePendingRestores();
                    }
                }
            } else if (entry.inventorySnapshot != null) {
                PENDING_RESTORES.put(uuid, new PendingRestoreRecord(safePriorGameType, false, entry.inventorySnapshot));
                savePendingRestores();
                LOGGER.info("[RepairMode] match active: revoked creative for {} and deferred inventory restore until lobby", uuid);
            }
        } else {
            PENDING_RESTORES.put(uuid, new PendingRestoreRecord(safePriorGameType, true, entry.inventorySnapshot));
            savePendingRestores();
        }
        REPAIRS.remove(uuid, entry);
        GAME_MODE_REFRESH.remove(uuid);
        REFRESH_WAS_FLYING.remove(uuid);
        LOGGER.info("[RepairMode] {} exited repair mode, released map={}", uuid, entry.mapId);
        return true;
    }

    /** 断线时自动解锁（由 DISCONNECT 事件调用）。
     *  服务器入口只用于解析记录中的来源维度。 */
    public static void onPlayerDisconnect(UUID uuid, MinecraftServer server) {
        if (uuid == null) return;
        ServerLevel level = (server != null) ? server.overworld() : null;
        exit(uuid, level);
    }

    /** 异常兜底：释放「玩家已离线但仍持锁」的记录（覆盖服务器崩溃/异常断线）。 */
    public static void checkAbnormal(MinecraftServer server) {
        if (server == null) return;
        for (UUID uuid : REPAIRS.keySet()) {
            if (server.getPlayerList().getPlayer(uuid) == null) {
                LOGGER.warn("[RepairMode] abnormal state: player {} offline but still holds repair lock; releasing", uuid);
                exit(uuid, server.overworld());
            }
        }
    }

    /** 停服清理：恢复所有维修员参与状态与模式并清空。
     *  遍历时先收集快照再逐个退出，避免 ConcurrentModificationException。 */
    public static void resetAll(MinecraftServer server) {
        List<UUID> all = new ArrayList<>(REPAIRS.keySet());
        ServerLevel level = (server != null) ? server.overworld() : null;
        for (UUID uuid : all) {
            exit(uuid, level);
        }
        savePendingRestores();
        GAME_MODE_REFRESH.clear();
        REFRESH_WAS_FLYING.clear();
    }

    public static boolean isRepairer(UUID uuid) {
        return uuid != null && REPAIRS.containsKey(uuid);
    }

    public static boolean isRepairer(ServerPlayer player) {
        return player != null && isRepairer(player.getUUID());
    }

    public static boolean isRepairer(Player player) {
        return player != null && isRepairer(player.getUUID());
    }

    /** 当前被锁定的地图集合。 */
    public static Set<String> getLockedMapIds() {
        Set<String> ids = Collections.newSetFromMap(new ConcurrentHashMap<>());
        for (RepairEntry e : REPAIRS.values()) {
            if (e.mapId != null && !e.mapId.isBlank()) ids.add(e.mapId);
        }
        return ids;
    }

    /** 某地图当前是否被任意维修员锁定（从投票池排除）。 */
    public static boolean isMapLocked(String mapId) {
        if (mapId == null || mapId.isBlank()) return false;
        for (RepairEntry e : REPAIRS.values()) {
            if (mapId.equals(e.mapId)) return true;
        }
        return false;
    }

    /** 强制解锁一张地图：移除该地图所有负责玩家并返回被移除的玩家数。 */
    public static int unlockMap(String mapId, MinecraftServer server) {
        if (mapId == null || mapId.isBlank()) return 0;
        int removed = 0;
        ServerLevel level = (server != null) ? server.overworld() : null;
        for (UUID uuid : new ArrayList<>(REPAIRS.keySet())) {
            RepairEntry e = REPAIRS.get(uuid);
            if (e != null && mapId.equals(e.mapId)) {
                if (exit(uuid, level)) removed++;
            }
        }
        return removed;
    }

    /** 维修记录快照（供 list 命令展示）。 */
    public static List<RepairEntryView> list() {
        List<RepairEntryView> out = new ArrayList<>();
        for (RepairEntry e : REPAIRS.values()) {
            out.add(new RepairEntryView(e.playerName, e.mapId, e.lockedAtMs));
        }
        return out;
    }

    /** list 命令的只读视图。 */
    public record RepairEntryView(String playerName, String mapId, long lockedAtMs) {}

    /** Resolves only the recorded source; missing worlds never fall back to the lobby. */
    static <W> boolean restoreParticipation(ResourceKey<Level> source,
            java.util.function.Function<ResourceKey<Level>, W> lookup,
            java.util.function.Consumer<W> restore) {
        try {
            W world = lookup.apply(source);
            if (world == null) return false;
            restore.accept(world);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[RepairMode] restore participation failed in {}", source, t);
            return false;
        }
    }

    /**
     * Pure testable deferred-restore state machine mirroring {@link #exit} / {@link #tryFlushPendingRestore}
     * for unit tests covering online cancel during match, offline cross-match reconnect, and server restart.
     */
    static final class DeferredRestoreCoordinator<S> {
        record Pending<S>(GameType priorGameType, boolean needsCreativeRevoke, S snapshot) {}

        interface PlayerPort<S> {
            void clearRepairItemsAndEffects();
            void setGameMode(GameType mode);
            void applySnapshot(S snapshot);
        }

        private final Map<UUID, Pending<S>> pending = new LinkedHashMap<>();

        void onExit(UUID playerId, GameType priorGameType, S snapshot,
                    @Nullable PlayerPort<S> onlinePlayer, boolean matchActive) {
            GameType safeMode = sanitizeTargetGameType(priorGameType);
            if (onlinePlayer != null) {
                onlinePlayer.clearRepairItemsAndEffects();
                onlinePlayer.setGameMode(safeMode);
                if (!matchActive) {
                    onlinePlayer.applySnapshot(snapshot);
                    pending.remove(playerId);
                } else {
                    pending.put(playerId, new Pending<>(safeMode, false, snapshot));
                }
            } else {
                pending.put(playerId, new Pending<>(safeMode, true, snapshot));
            }
        }

        boolean flushIfReady(UUID playerId, PlayerPort<S> onlinePlayer, boolean matchActive) {
            Pending<S> record = pending.get(playerId);
            if (record == null) return false;
            if (record.needsCreativeRevoke()) {
                onlinePlayer.clearRepairItemsAndEffects();
                onlinePlayer.setGameMode(record.priorGameType());
                record = new Pending<>(record.priorGameType(), false, record.snapshot());
                pending.put(playerId, record);
            }
            if (matchActive) {
                return false;
            }
            onlinePlayer.applySnapshot(record.snapshot());
            pending.remove(playerId);
            return true;
        }

        boolean hasPending(UUID playerId) {
            return pending.containsKey(playerId);
        }

        Map<UUID, Pending<S>> exportSnapshot() {
            return Map.copyOf(pending);
        }

        void clearInMemory() {
            pending.clear();
        }

        void importSnapshot(Map<UUID, Pending<S>> loaded) {
            pending.clear();
            pending.putAll(loaded);
        }
    }

    static boolean hasPendingRestoreForTest(UUID playerId) {
        return playerId != null && PENDING_RESTORES.containsKey(playerId);
    }

    static @Nullable PendingRestoreRecord peekPendingRestoreForTest(UUID playerId) {
        return playerId == null ? null : PENDING_RESTORES.get(playerId);
    }

    static void putPendingRestoreForTest(UUID playerId, PendingRestoreRecord record) {
        PENDING_RESTORES.put(playerId, record);
        savePendingRestores();
    }

    static void clearPendingInMemoryForTest() {
        PENDING_RESTORES.clear();
    }
}

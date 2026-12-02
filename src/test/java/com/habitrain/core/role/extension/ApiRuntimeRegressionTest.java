package com.habitrain.core.role.extension;

import com.habitrain.core.api.*;
import com.habitrain.core.api.role.v2.*;
import com.habitrain.core.api.role.v2.action.*;
import com.habitrain.core.api.role.v2.behavior.*;
import com.habitrain.core.role.action.RoleActionServiceImpl;
import com.habitrain.core.role.behavior.RoleHookRegistry;
import com.habitrain.core.role.config.RoleExtensionConfigService;
import com.habitrain.core.role.snapshot.*;
import com.habitrain.core.task.TaskManager;
import com.habitrain.core.vote.OptionVoteManager;
import net.minecraft.SharedConstants;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Real Minecraft objects run in an isolated bootstrapped test JVM. */
class ApiRuntimeRegressionTest {
    private static final String PROVIDER = "audit_provider";
    private static final RoleKey ROLE = RoleKey.of("starrailexpress", "civilian");
    private RoleExtensionRegistry.RegistrationSnapshot registrySnapshot;
    private RoleActionServiceImpl actions;

    @BeforeAll static void bootstrap() { SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); }
    @BeforeEach void prepare() {
        registrySnapshot = RoleExtensionRegistry.INSTANCE.snapshotForTransaction(false);
        actions = (RoleActionServiceImpl) RoleActionApi.instance();
        actions.clear(true);
        RoleHookRegistry.INSTANCE.clear();
        RoleSnapshotManager.INSTANCE.clear();
        RoleExtensionConfigService.INSTANCE.resetForTests();
        TaskManager.getInstance().clearAll();
        OptionVoteManager.resetAll();
    }
    @AfterEach void cleanup() {
        actions.clear(true);
        actions.setS2cSender(null);
        actions.setResultSender(null);
        actions.setCurrentRoleLookup(null);
        actions.setAliveLookup(null);
        RoleHookRegistry.INSTANCE.clear();
        RoleSnapshotManager.INSTANCE.clear();
        RoleExtensionConfigService.INSTANCE.resetForTests();
        RoleExtensionRegistry.INSTANCE.restoreTransactionSnapshot(registrySnapshot);
        TaskManager.getInstance().clearAll();
        OptionVoteManager.resetAll();
    }

    @ParameterizedTest @EnumSource(RoleActionDirection.class)
    void publicRegistrationRealCompilerAndBothNetworkDirectionsKeepRoundGates(RoleActionDirection direction) throws Exception {
        var tx = RoleExtensionRegistry.INSTANCE.begin(PROVIDER);
        RoleExtensionRegistrar registrar = new ScopedRoleExtensionRegistrar(tx);
        var id = ResourceLocation.parse(PROVIDER + ":action");
        AtomicInteger handled = new AtomicInteger();
        registrar.action(RoleActionSpec.of(id).role(ROLE).direction(direction).ratePerSecond(100)
                .handler(ctx -> { handled.incrementAndGet(); return RoleActionResult.success(); }).build());
        registrar.hooks(ROLE, RoleHooks.builder().lifecycle(new RoleLifecycleHooks() {}).build());
        tx.commit();
        ServerPlayer player = allocate(ServerPlayer.class);
        player.setUUID(UUID.randomUUID());
        actions.setCurrentRoleLookup(p -> ROLE);
        actions.setAliveLookup(p -> true);
        AtomicInteger pushes = new AtomicInteger();
        actions.setS2cSender((p, action, bytes) -> pushes.incrementAndGet());
        var snapshot = RoleSnapshotCompiler.compile(new RoleSnapshotId(1001), Map.of());
        assertTrue(snapshot.isBehaviorEntryEnabled(PROVIDER, id.toString()));
        assertTrue(snapshot.enabledBehaviorEntries().stream().anyMatch(e -> e.entryId().contains("$hooks:")));
        RoleSnapshotManager.INSTANCE.setLobby(snapshot);
        checkDirections(player, id, direction, 1, handled, pushes, 1);
        RoleSnapshotManager.INSTANCE.beginRound();
        RoleExtensionConfigService.INSTANCE.setProviderEnabled(PROVIDER, false);
        RoleSnapshotManager.INSTANCE.queuePending(RoleSnapshotCompiler.compile(new RoleSnapshotId(1002), Map.of()));
        checkDirections(player, id, direction, 2, handled, pushes, 2);
        RoleSnapshotManager.INSTANCE.endRound();
        RoleSnapshotManager.INSTANCE.activatePending();
        assertEquals(RoleActionResult.CONFIG_DISABLED, actions.receiveC2S(player, id, new byte[0], 3).reasonKey());
        actions.sendTo(player, id, new byte[0]);
        assertEquals(direction == RoleActionDirection.C2S ? 0 : 2, pushes.get());
        RoleExtensionConfigService.INSTANCE.setProviderEnabled(PROVIDER, true);
        RoleExtensionConfigService.INSTANCE.setEntryEnabled(id.toString(), false);
        assertFalse(RoleSnapshotCompiler.compile(new RoleSnapshotId(1003), Map.of()).isBehaviorEntryEnabled(PROVIDER, id.toString()));
        RoleExtensionConfigService.INSTANCE.setEntryEnabled(id.toString(), true);
        RoleSnapshotManager.INSTANCE.setLobby(RoleSnapshotCompiler.compile(new RoleSnapshotId(1004), Map.of()));
        checkDirections(player, id, direction, 4, handled, pushes, 3);
    }

    private void checkDirections(ServerPlayer player, ResourceLocation id, RoleActionDirection direction,
                                 int sequence, AtomicInteger handled, AtomicInteger pushes, int expected) {
        if (direction != RoleActionDirection.S2C) assertTrue(actions.receiveC2S(player, id, new byte[0], sequence).ok());
        actions.sendTo(player, id, new byte[0]);
        assertEquals(direction == RoleActionDirection.S2C ? 0 : expected, handled.get());
        assertEquals(direction == RoleActionDirection.C2S ? 0 : expected, pushes.get());
    }

    @Test void callbackErrorStillReclaimsAndKeepsOriginalError() throws Exception {
        Player player = player();
        var failure = new IllegalStateException("provider reclaim failed");
        var task = new TaskInstance(new TaskDefinition.Builder(PROVIDER, "gift")
                .onReclaim((p, t) -> { throw failure; }).build());
        var sword = grant(player, task);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> ItemReclaimHelper.reclaimForTask(player, task)));
        assertTrue(sword.isEmpty());
    }

    @Test void cancellationPreservesOtherOwnersAndEarlierAssignmentRewards() throws Exception {
        Player owner = player();
        Player other = player();
        var definition = new TaskDefinition.Builder(PROVIDER, "scoped_gift").build();
        var previous = new TaskInstance(definition);
        var current = new TaskInstance(definition);
        var oldReward = ItemReclaimHelper.tagGrantedItem(new ItemStack(Items.DIAMOND), owner, previous);
        var otherReward = ItemReclaimHelper.tagGrantedItem(new ItemStack(Items.EMERALD), other, current);
        var currentGrant = ItemReclaimHelper.tagGrantedItem(new ItemStack(Items.IRON_SWORD), owner, current);
        owner.getInventory().items.set(0, oldReward);
        owner.getInventory().items.set(1, otherReward);
        owner.getInventory().items.set(2, currentGrant);

        ItemReclaimHelper.reclaimForTask(owner, current);

        assertFalse(oldReward.isEmpty());
        assertFalse(otherReward.isEmpty());
        assertTrue(currentGrant.isEmpty());
        assertNotEquals(previous.getInstanceId(), current.getInstanceId());
        assertEquals(current.getInstanceId(), current.toNbt().getUUID("instanceId"));
    }

    @ParameterizedTest @ValueSource(strings = {"cancel", "fail", "timeout", "reconnect"})
    void taskRemovalPathsReclaimAfterProviderThrows(String path) throws Exception {
        Player player = player();
        AtomicInteger callbacks = new AtomicInteger();
        var task = new TaskInstance(new TaskDefinition.Builder(PROVIDER, "gift").timeLimit(1)
                .onReclaim((p, t) -> { callbacks.incrementAndGet(); throw new IllegalStateException("provider fault"); }).build());
        var sword = grant(player, task);
        var manager = TaskManager.getInstance();
        manager.setActiveTask(player.getUUID(), task);
        if (path.equals("fail")) task.markFailed();
        if (path.equals("timeout")) {
            for (int i = 0; i < 20; i++) task.tick(player);
            assertTrue(task.isFailed());
        }
        if (path.equals("reconnect")) {
            task.setDimension(Level.OVERWORLD);
            manager.unbindOwner(player.getUUID());
            manager.clearActiveTasksForLevel(Level.OVERWORLD);
            assertFalse(sword.isEmpty());
            manager.flushPendingReclaim(player);
            manager.flushPendingReclaim(player);
        } else manager.cancelTrackedTask(player, task);
        assertTrue(sword.isEmpty());
        assertNull(manager.getActiveTask(player.getUUID()));
        assertEquals(1, callbacks.get());
    }

    @Test void invalidVoteDoesNotTouchWorldOrExistingSession() throws Exception {
        ServerLevel unavailableWorld = allocate(ServerLevel.class);
        List<VoteOption> tooMany = java.util.stream.IntStream.range(0, 65).mapToObj(i -> new VoteOption("id" + i, "Name")).toList();
        assertFalse(OptionVoteManager.start(unavailableWorld, "audit", "", "", tooMany, 10, null));
        assertFalse(OptionVoteManager.start(unavailableWorld, "audit", "x".repeat(129), "", List.of(new VoteOption("a", "A")), 10, null));
        assertFalse(OptionVoteManager.start(unavailableWorld, "audit", "", "x".repeat(257), List.of(new VoteOption("a", "A")), 10, null));
        var dimension = Level.class.getDeclaredField("dimension");
        dimension.setAccessible(true);
        dimension.set(unavailableWorld, Level.OVERWORLD);
        var players = ServerLevel.class.getDeclaredField("players");
        players.setAccessible(true);
        players.set(unavailableWorld, new ArrayList<ServerPlayer>());
        assertTrue(OptionVoteManager.start(unavailableWorld, "existing", "", "", List.of(new VoteOption("a", "A")), 10, null));
        assertFalse(OptionVoteManager.start(unavailableWorld, "replacement", "", "", tooMany, 10, null));
        assertEquals("existing", OptionVoteManager.currentVoteId(unavailableWorld));
    }

    @Test void failedOpeningBroadcastReleasesVoteSession() throws Exception {
        ServerLevel unavailableWorld = allocate(ServerLevel.class);
        var dimension = Level.class.getDeclaredField("dimension");
        dimension.setAccessible(true);
        dimension.set(unavailableWorld, Level.OVERWORLD);
        // players() on the uninitialized host fails inside the real broadcaster.
        AtomicInteger callbacks = new AtomicInteger();
        assertFalse(OptionVoteManager.start(unavailableWorld, "audit", "", "", List.of(new VoteOption("a", "A")), 10,
                result -> callbacks.incrementAndGet()));
        assertNull(OptionVoteManager.currentVoteId(unavailableWorld));
        assertEquals(0, callbacks.get());
    }

    private static ItemStack grant(Player player, TaskInstance task) {
        ItemStack item = ItemReclaimHelper.tagGrantedItem(new ItemStack(Items.DIAMOND_SWORD), task.getFullId());
        player.getInventory().items.set(0, item);
        return item;
    }

    @Test void handshakeFingerprintDetectsItemTypeCountAndComponents() throws Exception {
        ItemStack plain = new ItemStack(Items.DIAMOND, 2);
        ItemStack renamed = plain.copy();
        renamed.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                net.minecraft.network.chat.Component.literal("different template"));
        assertNotEquals(definitionHash(plain), definitionHash(new ItemStack(Items.EMERALD, 2)));
        assertNotEquals(definitionHash(plain), definitionHash(new ItemStack(Items.DIAMOND, 3)));
        assertNotEquals(definitionHash(plain), definitionHash(renamed));
        assertEquals(definitionHash(renamed), definitionHash(renamed.copy()));
    }

    @Test void repairModePendingRestorePersistsInventoryExtraSlotsAndGameModeAcrossRestart() throws Exception {
        var registries = net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(
                net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
        var tempWorld = java.nio.file.Files.createTempDirectory("habitrain-repair-persist-test");
        UUID playerId = UUID.randomUUID();
        try {
            ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
            sword.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                    net.minecraft.network.chat.Component.literal("Repairer Keepsake"));
            ItemStack helmet = new ItemStack(Items.IRON_HELMET);
            ItemStack shield = new ItemStack(Items.SHIELD);
            ItemStack extra = new ItemStack(Items.COMPASS, 2);
            ItemStack carried = new ItemStack(Items.GOLD_INGOT, 3);
            var effect = new net.minecraft.world.effect.MobEffectInstance(
                    net.minecraft.world.effect.MobEffects.NIGHT_VISION, 200, 1);

            var items = new ArrayList<ItemStack>(java.util.Collections.nCopies(36, ItemStack.EMPTY));
            items.set(4, sword);
            var armor = new ArrayList<ItemStack>(java.util.Collections.nCopies(4, ItemStack.EMPTY));
            armor.set(3, helmet);
            var offhand = new ArrayList<ItemStack>(List.of(shield));
            var extraSlots = Map.of(ResourceLocation.parse("habitrain_core:badge"), extra);

            // Construct via reflection (package-private inside RepairModeManager) to test real disk round-trip
            var snapCtor = Class.forName("com.habitrain.core.game.sre.mode.RepairModeManager$InventorySnapshot")
                    .getDeclaredConstructor(List.class, List.class, List.class, Map.class, ItemStack.class, List.class);
            snapCtor.setAccessible(true);
            Object snapshot = snapCtor.newInstance(items, armor, offhand, extraSlots, carried, List.of(effect));

            var recClass = Class.forName("com.habitrain.core.game.sre.mode.RepairModeManager$PendingRestoreRecord");
            var recCtor = recClass.getDeclaredConstructor(net.minecraft.world.level.GameType.class, boolean.class, snapshot.getClass());
            recCtor.setAccessible(true);
            Object record = recCtor.newInstance(net.minecraft.world.level.GameType.SURVIVAL, true, snapshot);

            var bind = com.habitrain.core.game.sre.mode.RepairModeManager.class
                    .getDeclaredMethod("bindWorldStore", java.nio.file.Path.class, net.minecraft.core.HolderLookup.Provider.class);
            bind.setAccessible(true);
            var put = com.habitrain.core.game.sre.mode.RepairModeManager.class
                    .getDeclaredMethod("putPendingRestoreForTest", UUID.class, recClass);
            put.setAccessible(true);
            var clearMem = com.habitrain.core.game.sre.mode.RepairModeManager.class
                    .getDeclaredMethod("clearPendingInMemoryForTest");
            clearMem.setAccessible(true);
            var peek = com.habitrain.core.game.sre.mode.RepairModeManager.class
                    .getDeclaredMethod("peekPendingRestoreForTest", UUID.class);
            peek.setAccessible(true);

            // 1. Bind world, save pending restore, simulate server stop clearing memory
            bind.invoke(null, tempWorld, registries);
            put.invoke(null, playerId, record);
            clearMem.invoke(null);
            assertNull(peek.invoke(null, playerId));

            // 2. Simulate server restart reloading persisted restores from world directory
            bind.invoke(null, tempWorld, registries);
            Object reloaded = peek.invoke(null, playerId);
            assertNotNull(reloaded, "persisted repair snapshot must survive server restart");

            var priorField = recClass.getDeclaredField("priorGameType");
            priorField.setAccessible(true);
            assertEquals(net.minecraft.world.level.GameType.SURVIVAL, priorField.get(reloaded));
            var revokeField = recClass.getDeclaredField("needsCreativeRevoke");
            revokeField.setAccessible(true);
            assertEquals(true, revokeField.get(reloaded));

            var snapField = recClass.getDeclaredField("inventorySnapshot");
            snapField.setAccessible(true);
            Object reloadedSnap = snapField.get(reloaded);
            assertNotNull(reloadedSnap);

            var itemsField = reloadedSnap.getClass().getDeclaredField("items");
            itemsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<ItemStack> reloadedItems = (List<ItemStack>) itemsField.get(reloadedSnap);
            assertEquals("Repairer Keepsake", reloadedItems.get(4).getHoverName().getString());

            var extraField = reloadedSnap.getClass().getDeclaredField("extraSlots");
            extraField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<ResourceLocation, ItemStack> reloadedExtra = (Map<ResourceLocation, ItemStack>) extraField.get(reloadedSnap);
            assertEquals(2, reloadedExtra.get(ResourceLocation.parse("habitrain_core:badge")).getCount());

            var carriedField = reloadedSnap.getClass().getDeclaredField("carried");
            carriedField.setAccessible(true);
            assertEquals(3, ((ItemStack) carriedField.get(reloadedSnap)).getCount());

            var effectsField = reloadedSnap.getClass().getDeclaredField("effects");
            effectsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<net.minecraft.world.effect.MobEffectInstance> reloadedEffects =
                    (List<net.minecraft.world.effect.MobEffectInstance>) effectsField.get(reloadedSnap);
            assertEquals(1, reloadedEffects.size());
            assertEquals(1, reloadedEffects.getFirst().getAmplifier());

            bind.invoke(null, null, null);
        } finally {
            try (var walk = java.nio.file.Files.walk(tempWorld)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test void throwingModeGetIdAfterRegistrationDoesNotLeakReservationOrSkipCleanup() throws Exception {
        ServerLevel level = allocate(ServerLevel.class);
        var dimField = Level.class.getDeclaredField("dimension");
        dimField.setAccessible(true);
        dimField.set(level, Level.OVERWORLD);

        var throwOnGetId = new java.util.concurrent.atomic.AtomicBoolean(false);
        var throwOnPreStart = new java.util.concurrent.atomic.AtomicBoolean(false);
        var cleanupCalls = new AtomicInteger();
        var endCalls = new AtomicInteger();

        GameMode flaky = new GameMode() {
            @Override public String getId() {
                if (throwOnGetId.get()) {
                    throw new IllegalStateException("flaky getId");
                }
                return "test_mod:flaky_id_mode";
            }
            @Override public String getDisplayName() { return "Flaky"; }
            @Override public List<TaskCategory> getTaskCategories() { return List.of(); }
            @Override public boolean isActive(ServerLevel lvl) { return false; }
            @Override public void onPreStart(ServerLevel lvl) {
                if (throwOnPreStart.get()) throw new IllegalStateException("prestart failed");
            }
            @Override public void onEnd(ServerLevel lvl, WinResult r) { endCalls.incrementAndGet(); }
            @Override public void onCleanup(ServerLevel lvl) { cleanupCalls.incrementAndGet(); }
        };

        com.habitrain.core.game.sre.match.ServerMatchContext.GATE.reset();
        var spiBridgeField = com.habitrain.core.api.spi.CoreSpi.class.getDeclaredField("sreRuntime");
        spiBridgeField.setAccessible(true);
        Object prevBridge = spiBridgeField.get(null);
        com.habitrain.core.api.spi.SreRuntimeBridge testBridge = new com.habitrain.core.api.spi.SreRuntimeBridge() {
            @Override public boolean startNativeMode(GameMode mode, ServerLevel lvl) { return false; }
            @Override public boolean reserveMatch(ServerLevel lvl) {
                return com.habitrain.core.game.sre.match.ServerMatchContext.GATE.start(
                        lvl.dimension().location().toString());
            }
            @Override public void releaseMatch(ServerLevel lvl) {
                com.habitrain.core.game.sre.match.ServerMatchContext.GATE.release(
                        lvl.dimension().location().toString());
            }
            @Override public void matchStarted(ServerLevel lvl) {
                com.habitrain.core.game.sre.match.ServerMatchContext.GATE.transition(
                        lvl.dimension().location().toString(),
                        com.habitrain.core.game.sre.match.SingleMatchGate.Phase.RUNNING);
            }
            @Override public boolean isSreGameBlocking(ServerLevel lvl) { return false; }
            @Override public Optional<GameMode> resolveActiveForPlayer(net.minecraft.server.level.ServerPlayer p) { return Optional.empty(); }
            @Override public com.habitrain.core.api.match.MatchPhase matchPhase(Level lvl) { return com.habitrain.core.api.match.MatchPhase.UNKNOWN; }
            @Override public String matchModeId(ServerLevel lvl) { return ""; }
        };
        spiBridgeField.set(null, testBridge);

        String uniqueModeId = "flaky_id_mode_" + UUID.randomUUID().toString().replace("-", "");
        String fullId = "test_mod:" + uniqueModeId;
        GameModeRegistry.register("test_mod", uniqueModeId, flaky);

        try {
            throwOnGetId.set(true);

            // Case 1: start fails during onPreStart while getId() throws -> reservation must be released & cleanup run
            throwOnPreStart.set(true);
            assertThrows(IllegalStateException.class, () -> GameModeRegistry.start(fullId, level));
            assertFalse(GameModeRegistry.hasExplicitActiveMode(level));
            assertEquals(1, cleanupCalls.get());
            assertEquals(com.habitrain.core.game.sre.match.SingleMatchGate.Phase.LOBBY,
                    com.habitrain.core.game.sre.match.ServerMatchContext.GATE.snapshot().phase());

            // Case 2: normal start and stop while getId() throws -> onEnd, onCleanup, and releaseMatch all execute
            throwOnPreStart.set(false);
            GameModeRegistry.start(fullId, level);
            assertTrue(GameModeRegistry.hasExplicitActiveMode(level));

            GameModeRegistry.stop(level, WinResult.forceEnd("done"));
            assertFalse(GameModeRegistry.hasExplicitActiveMode(level));
            assertEquals(1, endCalls.get());
            assertEquals(2, cleanupCalls.get());
            assertEquals(com.habitrain.core.game.sre.match.SingleMatchGate.Phase.LOBBY,
                    com.habitrain.core.game.sre.match.ServerMatchContext.GATE.snapshot().phase());

            // Case 3: subsequent match can start immediately
            GameModeRegistry.start(fullId, level);
            assertTrue(GameModeRegistry.hasExplicitActiveMode(level));
            GameModeRegistry.stop(level);
            assertEquals(com.habitrain.core.game.sre.match.SingleMatchGate.Phase.LOBBY,
                    com.habitrain.core.game.sre.match.ServerMatchContext.GATE.snapshot().phase());
        } finally {
            spiBridgeField.set(null, prevBridge);
            com.habitrain.core.game.sre.match.ServerMatchContext.GATE.reset();
        }
    }

    @Test void offlinePendingTaskReclaimPersistsAcrossRestartAndOnlyReclaimsUnfinishedTaskItems() throws Exception {
        java.nio.file.Path tempWorld = java.nio.file.Files.createTempDirectory("habitrain-task-reclaim-");
        TaskManager mgr = TaskManager.getInstance();
        try {
            mgr.clearAll();
            mgr.bindWorldStore(tempWorld);

            Player player = player();
            UUID playerId = player.getUUID();
            TaskDefinition unfinishedDef = new TaskDefinition.Builder("audit_mod", "unfinished_reclaim_task").build();
            TaskDefinition completedDef = new TaskDefinition.Builder("audit_mod", "completed_keep_task").build();
            TaskInstance unfinished = new TaskInstance(unfinishedDef);
            TaskInstance completed = new TaskInstance(completedDef);

            // Grant an item for the unfinished task, an item for a completed task, and an ordinary item
            ItemStack unfinishedItem = new ItemStack(Items.PAPER);
            ItemReclaimHelper.tagGrantedItem(unfinishedItem, player, unfinished);
            ItemStack completedItem = new ItemStack(Items.BOOK);
            ItemReclaimHelper.tagGrantedItem(completedItem, player, completed);
            ItemStack personalItem = new ItemStack(Items.APPLE);
            player.getInventory().setItem(0, unfinishedItem);
            player.getInventory().setItem(1, completedItem);
            player.getInventory().setItem(2, personalItem);

            // Player goes offline before round ends -> endAllActiveTasks(null) enqueues pending reclaim & saves to disk
            mgr.setActiveTask(playerId, unfinished);
            mgr.endAllActiveTasks(null);

            // Simulate full server shutdown (clearAll flushes & wipes memory) and restart (bindWorldStore reloads from disk)
            mgr.clearAll();
            mgr.bindWorldStore(tempWorld);

            // Player logs back in after restart -> flushPendingReclaim reclaims ONLY unfinished task's item!
            mgr.flushPendingReclaim(player);
            assertTrue(player.getInventory().getItem(0).isEmpty(),
                    "unfinished task item must be reclaimed after server restart");
            assertEquals(Items.BOOK, player.getInventory().getItem(1).getItem(),
                    "completed task item must not be reclaimed");
            assertEquals(Items.APPLE, player.getInventory().getItem(2).getItem(),
                    "personal item must not be reclaimed");
        } finally {
            mgr.clearAll();
            try (var walk = java.nio.file.Files.walk(tempWorld)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static String definitionHash(ItemStack item) throws Exception {
        var key = RoleKey.of("audit_provider", "hash_template");
        var definition = com.habitrain.core.api.role.v2.definition.RoleDefinition.builder(key)
                .presentation(com.habitrain.core.api.role.v2.definition.RolePresentation.builder().build())
                .faction(com.habitrain.core.api.role.v2.definition.RoleFactionProfile.builder().innocent().build())
                .spawn(com.habitrain.core.api.role.v2.definition.RoleSpawnProfile.builder().build())
                .compatibility(com.habitrain.core.api.role.v2.definition.RoleCompatibilityProfile.builder().build())
                .inventory(com.habitrain.core.api.role.v2.definition.RoleInventoryProfile.builder().item(item).build())
                .maxSprintTime(20).build();
        var managedField = RoleExtensionRegistry.class.getDeclaredField("managedRoles");
        managedField.setAccessible(true);
        managedField.set(RoleExtensionRegistry.INSTANCE, new LinkedHashMap<>(Map.of(key.location(), ManagedSRERole.from(definition))));
        return com.habitrain.core.role.config.RoleManifestHashes.definitionHash();
    }
    private static Player player() throws Exception {
        var player = allocate(net.minecraft.client.player.RemotePlayer.class);
        player.setUUID(UUID.randomUUID());
        var inventoryField = Arrays.stream(Player.class.getDeclaredFields())
                .filter(field -> field.getType() == Inventory.class).findFirst().orElseThrow();
        inventoryField.setAccessible(true);
        inventoryField.set(player, new Inventory(player));
        return player;
    }
    static <T> T allocate(Class<T> type) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }
}

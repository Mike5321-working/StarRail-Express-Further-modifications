package com.habitrain.core.game.sre.mode;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RepairModeManagerTest {

    // enter() needs a live ServerPlayer + ParticipationComponent; covered by fail-closed
    // branches in RepairModeManager.enter source, not mocked here.

    @Test
    void lockedAndRepairerQueriesRejectNullAndBlank() {
        assertFalse(RepairModeManager.isMapLocked(null));
        assertFalse(RepairModeManager.isMapLocked(""));
        assertFalse(RepairModeManager.isMapLocked("   "));
        assertFalse(RepairModeManager.isRepairer((UUID) null));
        assertFalse(RepairModeManager.getLockedMapIds().contains(""));
    }

    @Test
    void restorationResolvesRecordedDimensionAndNeverFallsBackToOverworld() {
        var lookedUp = new java.util.ArrayList<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>>();
        var restored = new java.util.ArrayList<String>();
        assertTrue(RepairModeManager.restoreParticipation(net.minecraft.world.level.Level.NETHER,
                key -> { lookedUp.add(key); return "nether"; }, restored::add));
        assertEquals(java.util.List.of(net.minecraft.world.level.Level.NETHER), lookedUp);
        assertEquals(java.util.List.of("nether"), restored);
        assertFalse(RepairModeManager.restoreParticipation(net.minecraft.world.level.Level.NETHER,
                key -> null, world -> { throw new AssertionError("no fallback world"); }));
        assertFalse(RepairModeManager.restoreParticipation(net.minecraft.world.level.Level.NETHER,
                key -> "nether", world -> { throw new IllegalStateException("injected restore failure"); }));
    }

    @Test
    void onlineCancelDuringMatchRevokesCreativeImmediatelyAndRestoresSnapshotInLobby() {
        var coordinator = new RepairModeManager.DeferredRestoreCoordinator<String>();
        UUID repairer = UUID.randomUUID();

        var mode = new java.util.concurrent.atomic.AtomicReference<>(net.minecraft.world.level.GameType.CREATIVE);
        var inventory = new java.util.concurrent.atomic.AtomicReference<>("creative_blocks");
        var clearCalls = new java.util.concurrent.atomic.AtomicInteger();
        var applyCalls = new java.util.concurrent.atomic.AtomicInteger();

        RepairModeManager.DeferredRestoreCoordinator.PlayerPort<String> port = new RepairModeManager.DeferredRestoreCoordinator.PlayerPort<>() {
            @Override public void clearRepairItemsAndEffects() { clearCalls.incrementAndGet(); inventory.set("empty"); }
            @Override public void setGameMode(net.minecraft.world.level.GameType m) { mode.set(m); }
            @Override public void applySnapshot(String snap) { applyCalls.incrementAndGet(); inventory.set(snap); }
        };

        // Online cancel while a match is running: creative revoked & repair items cleared immediately, snapshot deferred
        coordinator.onExit(repairer, net.minecraft.world.level.GameType.SURVIVAL, "pre_repair_kit", port, true);
        assertEquals(net.minecraft.world.level.GameType.SURVIVAL, mode.get());
        assertEquals("empty", inventory.get());
        assertEquals(1, clearCalls.get());
        assertEquals(0, applyCalls.get());
        assertTrue(coordinator.hasPending(repairer), "snapshot must be preserved while match is active");

        // Still during match: flush must NOT apply pre-repair inventory yet
        assertFalse(coordinator.flushIfReady(repairer, port, true));
        assertEquals("empty", inventory.get());
        assertTrue(coordinator.hasPending(repairer));

        // Match ends -> safe lobby phase: snapshot restored and record consumed
        assertTrue(coordinator.flushIfReady(repairer, port, false));
        assertEquals("pre_repair_kit", inventory.get());
        assertEquals(1, applyCalls.get());
        assertFalse(coordinator.hasPending(repairer), "pending record must be consumed after restoration");

        // Subsequent lobby ticks are no-ops
        assertFalse(coordinator.flushIfReady(repairer, port, false));
        assertEquals(1, applyCalls.get());
    }

    @Test
    void offlineDisconnectAcrossMatchAndServerRestartRestoresGameModeAndInventoryOnLogin() {
        var coordinator = new RepairModeManager.DeferredRestoreCoordinator<String>();
        UUID repairer = UUID.randomUUID();

        // Repairer disconnects -> offline exit records pending restore with creative revocation required
        coordinator.onExit(repairer, net.minecraft.world.level.GameType.ADVENTURE, "lobby_kit", null, true);
        assertTrue(coordinator.hasPending(repairer));

        // Server restarts before player logs back in: persist snapshot, clear memory, reload on restart
        var persisted = coordinator.exportSnapshot();
        coordinator.clearInMemory();
        assertFalse(coordinator.hasPending(repairer));
        coordinator.importSnapshot(persisted);
        assertTrue(coordinator.hasPending(repairer));

        var mode = new java.util.concurrent.atomic.AtomicReference<>(net.minecraft.world.level.GameType.CREATIVE);
        var inventory = new java.util.concurrent.atomic.AtomicReference<>("creative_leftover");
        var clearCalls = new java.util.concurrent.atomic.AtomicInteger();
        var applyCalls = new java.util.concurrent.atomic.AtomicInteger();
        RepairModeManager.DeferredRestoreCoordinator.PlayerPort<String> port = new RepairModeManager.DeferredRestoreCoordinator.PlayerPort<>() {
            @Override public void clearRepairItemsAndEffects() { clearCalls.incrementAndGet(); inventory.set("empty"); }
            @Override public void setGameMode(net.minecraft.world.level.GameType m) { mode.set(m); }
            @Override public void applySnapshot(String snap) { applyCalls.incrementAndGet(); inventory.set(snap); }
        };

        // Player logs back in while another match is active: creative is revoked immediately, snapshot stays deferred
        assertFalse(coordinator.flushIfReady(repairer, port, true));
        assertEquals(net.minecraft.world.level.GameType.ADVENTURE, mode.get());
        assertEquals("empty", inventory.get());
        assertEquals(1, clearCalls.get());
        assertEquals(0, applyCalls.get());
        assertTrue(coordinator.hasPending(repairer));

        // Match ends -> lobby phase restores inventory without revoking creative a second time
        assertTrue(coordinator.flushIfReady(repairer, port, false));
        assertEquals("lobby_kit", inventory.get());
        assertEquals(1, clearCalls.get());
        assertEquals(1, applyCalls.get());
        assertFalse(coordinator.hasPending(repairer));
    }
}

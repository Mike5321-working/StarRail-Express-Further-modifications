package com.habitrain.core.game.sre.role.sins.component;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for P0 #01: same-round reconnect state preservation for Wrath and Sloth.
 */
class SinReconnectStateTest {

    @AfterEach
    void cleanup() {
        WrathReconnectStore.clearAll();
        SlothReconnectStore.clearAll();
    }

    @Test
    void wrathPreservesThresholdAboveOneAndCountedDeathsAcrossSameRoundReconnect() {
        UUID wrathId = UUID.randomUUID();
        UUID ally1 = UUID.randomUUID();
        UUID ally2 = UUID.randomUUID();
        UUID ally3 = UUID.randomUUID();
        String round1 = "round-wrath-1";

        // Simulate 4 killers -> threshold = max(1, 4 - 1) = 3
        WrathReconnectStore.recordRoundThreshold(Level.OVERWORLD, round1, 3);
        var initial = WrathReconnectStore.restore(Level.OVERWORLD, round1, wrathId, false);
        assertNotNull(initial);
        assertEquals(3, initial.berserkThreshold());

        // Count 2 ally deaths (still below threshold 3 -> no berserk yet)
        var step1 = WrathReconnectStore.applyTeammateDeath(initial, ally1);
        assertTrue(step1.counted());
        assertFalse(step1.triggeredBerserk());
        var step2 = WrathReconnectStore.applyTeammateDeath(step1.snapshot(), ally2);
        assertTrue(step2.counted());
        assertFalse(step2.triggeredBerserk());
        // Duplicate death UUID must not double count
        var dup = WrathReconnectStore.applyTeammateDeath(step2.snapshot(), ally2);
        assertFalse(dup.counted());
        WrathReconnectStore.save(Level.OVERWORLD, round1, wrathId, step2.snapshot());

        // Same-round reconnect restores threshold=3, rage=2, counted UUIDs, and berserkTriggers=0
        var reconnected = WrathReconnectStore.restore(Level.OVERWORLD, round1, wrathId, false);
        assertNotNull(reconnected);
        assertEquals(3, reconnected.berserkThreshold(), "threshold > 1 must survive reconnect");
        assertEquals(2, reconnected.rage());
        assertEquals(2, reconnected.teammateDeaths());
        assertEquals(0, reconnected.berserkTriggers());

        // Already-counted ally remains deduplicated; 3rd distinct ally hits threshold 3 and triggers berserk once
        assertFalse(WrathReconnectStore.applyTeammateDeath(reconnected, ally1).counted());
        var step3 = WrathReconnectStore.applyTeammateDeath(reconnected, ally3);
        assertTrue(step3.counted());
        assertTrue(step3.triggeredBerserk());
        assertEquals(3, step3.snapshot().teammateDeaths());
        assertEquals(1, step3.snapshot().berserkTriggers());
        assertEquals(Set.of(ally1, ally2, ally3), step3.snapshot().countedTeammateDeaths());

        // Retiring the role clears player progress while keeping round threshold for future Wrath assignments
        WrathReconnectStore.clearPlayer(wrathId);
        var afterRetire = WrathReconnectStore.restore(Level.OVERWORLD, round1, wrathId, false);
        assertNotNull(afterRetire);
        assertEquals(3, afterRetire.berserkThreshold());
        assertEquals(0, afterRetire.rage());
        assertEquals(0, afterRetire.teammateDeaths());

        // New round resets round threshold and player snapshots
        WrathReconnectStore.resetRound(Level.OVERWORLD);
        assertNull(WrathReconnectStore.restore(Level.OVERWORLD, "round-wrath-2", wrathId, false));
    }

    @Test
    void slothPreservesInducedSleepLockCasterPoseAcrossDisconnectReconnectAndFormalRelease() {
        UUID victimId = UUID.randomUUID();
        UUID slothId = UUID.randomUUID();
        String round1 = "round-sloth-1";
        BlockPos anchorPos = new BlockPos(12, 65, -8);

        var sleeping = new SlothReconnectStore.State(
                false, 2, true, true, slothId, SlothReconnectStore.ReleaseReason.NONE,
                false, 12.5, 65.0, -7.5, 45.0f, 10.0f, anchorPos);
        SlothReconnectStore.save(Level.OVERWORLD, round1, victimId, sleeping);
        SlothReconnectStore.markSleeping(victimId);
        assertTrue(SlothReconnectStore.isSleeping(victimId));

        // Disconnect removes audio-thread set entry, but keeps round-scoped control state
        SlothReconnectStore.unmarkSleeping(victimId);
        assertFalse(SlothReconnectStore.isSleeping(victimId));

        // Same-round reconnect while still alive restores sleep lock, voice index, caster, pose, and ineligible flag
        var restored = SlothReconnectStore.restoreOnReconnect(Level.OVERWORLD, round1, victimId, true);
        assertNotNull(restored);
        assertTrue(restored.inducedSleeping());
        assertEquals(slothId, restored.inducedBySloth());
        assertEquals(SlothReconnectStore.ReleaseReason.NONE, restored.releaseReason());
        assertEquals(anchorPos, restored.sleepPos());
        assertEquals(12.5, restored.sleepX());
        assertTrue(SlothReconnectStore.isSleeping(victimId), "voice/action sleep index must be restored on reconnect");
        assertFalse(SlothSleepPolicy.canInduce(restored.completedSleepTasks(), restored.inducedSleeping(),
                SlothReconnectStore.wasInducedThisRound(Level.OVERWORLD, round1, victimId)));

        // Formal wake via shield break updates release reason; subsequent reconnect stays awake
        var woken = new SlothReconnectStore.State(
                false, 2, true, false, null, SlothReconnectStore.ReleaseReason.SHIELD_BROKEN,
                false, 0.0, 0.0, 0.0, 0.0f, 0.0f, BlockPos.ZERO);
        SlothReconnectStore.save(Level.OVERWORLD, round1, victimId, woken);
        SlothReconnectStore.unmarkSleeping(victimId);

        var afterWakeReconnect = SlothReconnectStore.restoreOnReconnect(Level.OVERWORLD, round1, victimId, true);
        assertNotNull(afterWakeReconnect);
        assertFalse(afterWakeReconnect.inducedSleeping());
        assertNull(afterWakeReconnect.inducedBySloth());
        assertEquals(SlothReconnectStore.ReleaseReason.SHIELD_BROKEN, afterWakeReconnect.releaseReason());
        assertFalse(SlothReconnectStore.isSleeping(victimId));

        // Eliminated player reconnecting while marked sleeping is formally released as ELIMINATED
        UUID victim2 = UUID.randomUUID();
        SlothReconnectStore.save(Level.OVERWORLD, round1, victim2, new SlothReconnectStore.State(
                true, 2, true, true, slothId, SlothReconnectStore.ReleaseReason.NONE,
                false, 1.0, 64.0, 1.0, 0f, 0f, BlockPos.ZERO));
        SlothReconnectStore.markSleeping(victim2);
        SlothReconnectStore.unmarkSleeping(victim2);
        var eliminatedReconnect = SlothReconnectStore.restoreOnReconnect(Level.OVERWORLD, round1, victim2, false);
        assertNotNull(eliminatedReconnect);
        assertFalse(eliminatedReconnect.inducedSleeping());
        assertFalse(eliminatedReconnect.forceNextSleepTask());
        assertEquals(SlothReconnectStore.ReleaseReason.ELIMINATED, eliminatedReconnect.releaseReason());
        assertFalse(SlothReconnectStore.isSleeping(victim2));
        assertTrue(SlothReconnectStore.wasInducedThisRound(Level.OVERWORLD, round1, victim2));
    }
}

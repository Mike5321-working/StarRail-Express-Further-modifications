package com.habitrain.core.game.sre.task;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MinigameRewardGuardTest {

    @AfterEach
    void cleanup() {
        MinigameRewardGuard.clearAll();
    }

    @Test
    void enforcesMatchRunningEligibilityAndSingleSettlement() {
        UUID player = UUID.randomUUID();
        BlockPos pos = new BlockPos(10, 64, 10);

        // Must reject when upstream failed, match is not running, minigame quest disabled, or player ineligible
        assertFalse(MinigameRewardGuard.tryClaim(false, true, true, true, Level.OVERWORLD, "r1", player, pos, "math", 100L));
        assertFalse(MinigameRewardGuard.tryClaim(true, false, true, true, Level.OVERWORLD, "r1", player, pos, "math", 100L));
        assertFalse(MinigameRewardGuard.tryClaim(true, true, false, true, Level.OVERWORLD, "r1", player, pos, "math", 100L));
        assertFalse(MinigameRewardGuard.tryClaim(true, true, true, false, Level.OVERWORLD, "r1", player, pos, "math", 100L));

        // First legitimate claim succeeds
        assertTrue(MinigameRewardGuard.tryClaim(true, true, true, true, Level.OVERWORLD, "r1", player, pos, "math", 100L));
        // Duplicate settlement for the same completion is rejected
        assertFalse(MinigameRewardGuard.tryClaim(true, true, true, true, Level.OVERWORLD, "r1", player, pos, "math", 100L));
        assertFalse(MinigameRewardGuard.tryClaim(true, true, true, true, Level.OVERWORLD, "r1", player, pos, "math", 105L));
        // After cooldown/next task or in a new round, claim succeeds again
        assertTrue(MinigameRewardGuard.tryClaim(true, true, true, true, Level.OVERWORLD, "r1", player, pos, "math", 125L));
        assertTrue(MinigameRewardGuard.tryClaim(true, true, true, true, Level.OVERWORLD, "r2", player, pos, "math", 125L));
    }
}

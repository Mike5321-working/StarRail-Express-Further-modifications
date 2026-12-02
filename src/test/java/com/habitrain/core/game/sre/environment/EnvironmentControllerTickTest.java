package com.habitrain.core.game.sre.environment;

import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnvironmentControllerTickTest {

    @AfterEach
    void cleanup() {
        EnvironmentController.resetDimensionTicks();
    }

    @Test
    void interleavedTwoDimensionsBothHitMaintenanceCadenceAndResetCleanly() {
        EnvironmentController.resetDimensionTicks();
        int overworldLobbyHits = 0;
        int matchDimensionHits = 0;

        // Simulate 200 server ticks where Overworld and Nether (active match dim) tick in fixed order every tick.
        for (int serverTick = 0; serverTick < 200; serverTick++) {
            int owTick = EnvironmentController.advanceDimensionTick(Level.OVERWORLD);
            if (EnvironmentController.shouldMaintainDimension(owTick, false)) {
                overworldLobbyHits++;
            }
            int matchTick = EnvironmentController.advanceDimensionTick(Level.NETHER);
            if (EnvironmentController.shouldMaintainDimension(matchTick, true)) {
                matchDimensionHits++;
            }
        }

        assertEquals(2, overworldLobbyHits, "Overworld lobby must maintain every 100 ticks even when interleaved");
        assertEquals(10, matchDimensionHits, "Active match dimension must maintain every 20 ticks even when interleaved");

        EnvironmentController.resetDimensionTicks();
        assertEquals(1, EnvironmentController.advanceDimensionTick(Level.OVERWORLD));
        assertTrue(EnvironmentController.shouldMaintainDimension(20, true));
    }
}

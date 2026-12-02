package com.habitrain.core.client.drone;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #34: initial drone state snapshot arriving in a newly joined world
 * BEFORE the first client tick must bind {@code lastWorld} first so {@code tickClient}
 * does not wipe the state while the server skips resending identical payloads.
 */
class DroneClientWorldTrackerTest {

    @Test
    void snapshotArrivingBeforeFirstTickIsPreservedAcrossSubsequentTicks() {
        DroneClientWorldTracker tracker = new DroneClientWorldTracker();
        Object world1 = new Object();
        AtomicReference<String> clientState = new AtomicReference<>("EMPTY");
        AtomicInteger resets = new AtomicInteger();

        // 1) S2C DroneStatePayload arrives immediately upon entering world1 (before first tickClient)
        assertTrue(tracker.syncWorld(world1, () -> {
            resets.incrementAndGet();
            clientState.set("EMPTY");
        }));
        clientState.set("HAS_STOWED_DRONE");
        assertEquals(1, resets.get());

        // 2) First tickClient runs in world1: must NOT reset the already-received snapshot!
        assertTrue(tracker.syncWorld(world1, () -> {
            resets.incrementAndGet();
            clientState.set("EMPTY");
        }));
        assertEquals("HAS_STOWED_DRONE", clientState.get());
        assertEquals(1, resets.get());

        // 3) Switching to world2 resets stale world1 state before applying world2 state
        Object world2 = new Object();
        assertTrue(tracker.syncWorld(world2, () -> {
            resets.incrementAndGet();
            clientState.set("EMPTY");
        }));
        assertEquals("EMPTY", clientState.get());
        assertEquals(2, resets.get());
        clientState.set("WORLD2_ACTIVE_DRONE");

        // 4) Leaving world (null) resets once and stays clean on subsequent null ticks
        assertFalse(tracker.syncWorld(null, () -> {
            resets.incrementAndGet();
            clientState.set("EMPTY");
        }));
        assertEquals("EMPTY", clientState.get());
        assertEquals(3, resets.get());

        assertFalse(tracker.syncWorld(null, () -> {
            resets.incrementAndGet();
            clientState.set("EMPTY");
        }));
        assertEquals(3, resets.get());
    }
}

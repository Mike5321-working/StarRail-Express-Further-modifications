package com.habitrain.core.client.drone;

import org.jetbrains.annotations.Nullable;

/**
 * Pure world-identity coordinator shared between incoming drone S2C packet handlers and
 * {@code tickClient}. Ensures a state snapshot arriving in a newly joined world BEFORE the
 * first client tick binds {@code lastWorld} first so the subsequent tick does not wipe it.
 */
final class DroneClientWorldTracker {
    private @Nullable Object lastWorld;

    /**
     * Synchronizes tracker with {@code currentWorld}, invoking {@code onReset} whenever a
     * transition occurs (including leaving a world to {@code null} or entering a new world).
     *
     * @return {@code true} if {@code currentWorld} is non-null and bound; {@code false} if null.
     */
    boolean syncWorld(@Nullable Object currentWorld, Runnable onReset) {
        if (currentWorld == null) {
            if (lastWorld != null) {
                onReset.run();
                lastWorld = null;
            }
            return false;
        }
        if (lastWorld != currentWorld) {
            onReset.run();
            lastWorld = currentWorld;
        }
        return true;
    }

    void clear() {
        lastWorld = null;
    }

    @Nullable Object currentWorld() {
        return lastWorld;
    }
}

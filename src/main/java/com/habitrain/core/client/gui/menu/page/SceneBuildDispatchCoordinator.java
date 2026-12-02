package com.habitrain.core.client.gui.menu.page;

import com.habitrain.core.config.ConfigSaveResult;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Coordinates scene asset build requests so a build packet is sent ONLY after THIS scene
 * configuration save is confirmed, and ONLY if the client is still on the same connection,
 * map key, background ID, and asset key.
 */
public final class SceneBuildDispatchCoordinator {
    public record Target(@Nullable Object connection, String mapKey, String backgroundId, String assetKey) {
        public boolean matches(@Nullable Target current) {
            return current != null
                    && connection != null
                    && connection == current.connection
                    && Objects.equals(mapKey, current.mapKey)
                    && Objects.equals(backgroundId, current.backgroundId)
                    && Objects.equals(assetKey, current.assetKey);
        }
    }

    private long generation;

    /** Invalidates any in-flight save-then-build callback (e.g. map/background switched or page closed). */
    public void invalidatePending() {
        generation++;
    }

    /**
     * Saves configuration first and dispatches {@code buildAction} strictly once when THIS save
     * confirms success and {@code currentTargetSupplier} still matches {@code expectedTarget}.
     *
     * @return {@code true} if the build was dispatched synchronously, {@code false} if deferred or aborted
     */
    public boolean saveAndDispatchBuild(Target expectedTarget,
                                        Supplier<Target> currentTargetSupplier,
                                        Supplier<ConfigSaveResult> saveAction,
                                        Consumer<Consumer<ConfigSaveResult>> registerCompletion,
                                        Consumer<String> buildAction) {
        Objects.requireNonNull(expectedTarget, "expectedTarget");
        Objects.requireNonNull(currentTargetSupplier, "currentTargetSupplier");
        Objects.requireNonNull(saveAction, "saveAction");
        Objects.requireNonNull(registerCompletion, "registerCompletion");
        Objects.requireNonNull(buildAction, "buildAction");

        long token = ++generation;
        ConfigSaveResult result = saveAction.get();
        if (result == null) {
            return false;
        }
        if (result.successful()) {
            return dispatchIfMatching(token, expectedTarget, currentTargetSupplier, buildAction);
        }
        if (result.submitted()) {
            registerCompletion.accept(confirmed -> {
                if (confirmed != null && confirmed.successful()) {
                    dispatchIfMatching(token, expectedTarget, currentTargetSupplier, buildAction);
                }
            });
            return false;
        }
        // BUSY / CONFLICT / FAILED: never dispatch a build against stale server config.
        return false;
    }

    private boolean dispatchIfMatching(long token, Target expectedTarget,
                                       Supplier<Target> currentTargetSupplier,
                                       Consumer<String> buildAction) {
        if (token != generation) {
            return false;
        }
        if (!expectedTarget.matches(currentTargetSupplier.get())) {
            return false;
        }
        buildAction.accept(expectedTarget.assetKey());
        return true;
    }
}

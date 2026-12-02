package com.habitrain.core.client.gui.menu.page;

import com.habitrain.core.config.ConfigSaveResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #22: scene asset build requests must be dispatched strictly once AFTER
 * THIS config save succeeds, and never on BUSY/CONFLICT/FAILED/timeout or after switching target.
 */
class SceneBuildDispatchCoordinatorTest {

    @Test
    void confirmedSaveDispatchesExactlyOneBuildForMatchingTarget() {
        Object conn = new Object();
        var coordinator = new SceneBuildDispatchCoordinator();
        var target = new SceneBuildDispatchCoordinator.Target(conn, "map_a", "default", "map_a");
        AtomicReference<Consumer<ConfigSaveResult>> completion = new AtomicReference<>();
        List<String> builds = new ArrayList<>();

        boolean sync = coordinator.saveAndDispatchBuild(
                target,
                () -> target,
                () -> new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "submitting"),
                completion::set,
                builds::add
        );

        assertFalse(sync);
        assertTrue(builds.isEmpty(), "Build must not be sent before config save is confirmed");
        assertNotNull(completion.get());

        completion.get().accept(ConfigSaveResult.saved());
        assertEquals(List.of("map_a"), builds, "Confirmed save must dispatch exactly one build");
    }

    @Test
    void busyConflictFailureAndTimeoutDispatchZeroBuilds() {
        Object conn = new Object();
        var coordinator = new SceneBuildDispatchCoordinator();
        var target = new SceneBuildDispatchCoordinator.Target(conn, "map_a", "clouds", "map_a#clouds");
        List<String> builds = new ArrayList<>();

        // 1) BUSY: earlier save still pending
        coordinator.saveAndDispatchBuild(
                target,
                () -> target,
                () -> ConfigSaveResult.busy("busy"),
                cb -> fail("BUSY must not attach completion callback"),
                builds::add
        );
        assertTrue(builds.isEmpty());

        // 2) CONFLICT on ack
        AtomicReference<Consumer<ConfigSaveResult>> cbRef = new AtomicReference<>();
        coordinator.saveAndDispatchBuild(
                target,
                () -> target,
                () -> new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "submitting"),
                cbRef::set,
                builds::add
        );
        cbRef.getAndSet(null).accept(new ConfigSaveResult(ConfigSaveResult.Status.CONFLICT, "conflict"));
        assertTrue(builds.isEmpty(), "CONFLICT must not trigger build");

        // 3) FAILED / timeout on ack
        coordinator.saveAndDispatchBuild(
                target,
                () -> target,
                () -> new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "submitting"),
                cbRef::set,
                builds::add
        );
        cbRef.getAndSet(null).accept(ConfigSaveResult.failed("timeout"));
        assertTrue(builds.isEmpty(), "Timeout/FAILED must not trigger build");
    }

    @Test
    void switchingBackgroundOrConnectionBeforeAckCancelsStaleBuild() {
        Object conn1 = new Object();
        Object conn2 = new Object();
        var coordinator = new SceneBuildDispatchCoordinator();
        var original = new SceneBuildDispatchCoordinator.Target(conn1, "map_a", "bg1", "map_a#bg1");
        AtomicReference<SceneBuildDispatchCoordinator.Target> current = new AtomicReference<>(original);
        AtomicReference<Consumer<ConfigSaveResult>> cbRef = new AtomicReference<>();
        List<String> builds = new ArrayList<>();

        coordinator.saveAndDispatchBuild(
                original,
                current::get,
                () -> new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "submitting"),
                cbRef::set,
                builds::add
        );

        // User switches background before server ack arrives
        current.set(new SceneBuildDispatchCoordinator.Target(conn1, "map_a", "bg2", "map_a#bg2"));
        cbRef.getAndSet(null).accept(ConfigSaveResult.saved());
        assertTrue(builds.isEmpty(), "Switching background before ack must cancel stale build");

        // Also test connection change
        var secondTarget = current.get();
        coordinator.saveAndDispatchBuild(
                secondTarget,
                current::get,
                () -> new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "submitting"),
                cbRef::set,
                builds::add
        );
        current.set(new SceneBuildDispatchCoordinator.Target(conn2, "map_a", "bg2", "map_a#bg2"));
        cbRef.getAndSet(null).accept(ConfigSaveResult.saved());
        assertTrue(builds.isEmpty(), "Reconnecting before ack must cancel stale build");
    }
}

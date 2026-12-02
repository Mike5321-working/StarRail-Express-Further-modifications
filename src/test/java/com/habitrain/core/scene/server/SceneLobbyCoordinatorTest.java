package com.habitrain.core.scene.server;

import com.habitrain.core.api.scene.SceneMotionSettings;
import com.habitrain.core.api.scene.model.SceneProfile;
import com.habitrain.core.api.scene.model.SceneRuntimeState;
import com.habitrain.core.api.scene.model.SceneLobbyPolicy;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for #45: polling while a manually activated normal scene is running must not
 * cache the desired lobby config as already applied, so deactivating that normal scene allows
 * the lobby background to restore on the next poll (while manually deactivating the lobby
 * itself keeps it off until configuration changes).
 */
class SceneLobbyCoordinatorTest {

    private static final String DIM = SceneProfile.DEFAULT_DIMENSION;
    private static final String LOBBY = SceneMotionSettings.LOBBY_MAP_KEY;

    @Test
    void deactivatingNormalSceneRestoresLobbyWhileManualLobbyDeactivationStaysOffUntilConfigChanges() {
        SceneMotionSettings settings = SceneMotionSettings.createDefault();
        settings.getOrCreateProfile(LOBBY).setEnabled(true);
        settings.getOrCreateProfile(LOBBY).setSpeedBlocksPerSecond(8);
        List<SceneMotionSettings.ResolvedBackground> desired = SceneLobbyPolicy.resolve(settings, DIM, false);
        assertFalse(desired.isEmpty());

        Map<String, List<SceneMotionSettings.ResolvedBackground>> appliedCache = new HashMap<>();

        // 1) Normal scene "snow" is active outside a match -> poll must NOT cache desired lobby as applied
        SceneRuntimeState normalScene = new SceneRuntimeState(true, 100L, 1, "snow", "", SceneProfile.createDefault());
        assertEquals(SceneRuntimeCoordinator.LobbyPollOutcome.NO_OP,
                SceneRuntimeCoordinator.evaluateLobbyPoll(DIM, normalScene, desired, appliedCache));
        assertFalse(appliedCache.containsKey(DIM),
                "Lobby config must not be marked applied while a normal scene prevented activation");

        // 2) Normal scene is manually deactivated -> next poll MUST restore lobby!
        SceneRuntimeCoordinator.onDeactivateForLobbyCache(DIM, normalScene, appliedCache);
        assertEquals(SceneRuntimeCoordinator.LobbyPollOutcome.ACTIVATE_LOBBY,
                SceneRuntimeCoordinator.evaluateLobbyPoll(DIM, SceneRuntimeState.INACTIVE, desired, appliedCache));

        // 3) Steady-state poll while lobby is active is a NO_OP
        SceneRuntimeState activeLobby = new SceneRuntimeState(true, 120L, 2, LOBBY, "", settings.getProfile(LOBBY).copy());
        assertEquals(SceneRuntimeCoordinator.LobbyPollOutcome.NO_OP,
                SceneRuntimeCoordinator.evaluateLobbyPoll(DIM, activeLobby, desired, appliedCache));

        // 4) Manually deactivating the lobby itself preserves the applied snapshot so it stays off
        SceneRuntimeCoordinator.onDeactivateForLobbyCache(DIM, activeLobby, appliedCache);
        assertEquals(SceneRuntimeCoordinator.LobbyPollOutcome.NO_OP,
                SceneRuntimeCoordinator.evaluateLobbyPoll(DIM, SceneRuntimeState.INACTIVE, desired, appliedCache));

        // 5) Editing lobby configuration triggers reactivation on the next poll
        settings.getOrCreateProfile(LOBBY).setSpeedBlocksPerSecond(14);
        List<SceneMotionSettings.ResolvedBackground> updatedDesired = SceneLobbyPolicy.resolve(settings, DIM, false);
        assertEquals(SceneRuntimeCoordinator.LobbyPollOutcome.ACTIVATE_LOBBY,
                SceneRuntimeCoordinator.evaluateLobbyPoll(DIM, SceneRuntimeState.INACTIVE, updatedDesired, appliedCache));
    }
}

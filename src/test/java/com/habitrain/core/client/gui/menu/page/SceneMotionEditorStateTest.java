package com.habitrain.core.client.gui.menu.page;

import com.habitrain.core.api.scene.SceneMotionSettings;
import com.habitrain.core.api.scene.model.SceneBackgroundConfig;
import com.habitrain.core.api.scene.model.SceneLoopDistanceMode;
import com.habitrain.core.api.scene.model.SceneLoopSettings;
import com.habitrain.core.api.scene.model.SceneProfile;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SceneMotionEditorStateTest {
    @Test
    void openingBackgroundOnlyMapDoesNotEnableOrPersistItsImplicitPrimary() {
        var settings = new SceneMotionSettings();
        var fallback = settings.getProfile(SceneMotionSettings.DEFAULT_MAP_KEY);
        fallback.setEnabled(true);
        var additional = new SceneProfile();
        additional.setEnabled(true);
        assertTrue(settings.putBackground("alpine", "clouds", new SceneBackgroundConfig("Clouds", additional)));

        var editor = new SceneMotionEditorState();
        editor.loadFromConfig(SceneMotionSettings.fromJson(settings.toJson()));
        var primary = editor.drafts().get("alpine");
        assertFalse(primary.isEnabled());
        assertFalse(editor.shouldPersist("alpine", primary.toProfile()));
        assertTrue(editor.backgroundDrafts().get("alpine").get("clouds").isEnabled());

        primary.getOrbit().setClockwise(!primary.getOrbit().isClockwise());
        assertTrue(editor.shouldPersist("alpine", primary.toProfile()));
    }

    @Test
    void blankCustomDistanceBlocksCustomModeButAllowsAutoAndLoopOffWhilePreservingLastValidDistance() {
        SceneLoopSettings previous = new SceneLoopSettings(true, SceneLoopDistanceMode.CUSTOM, 72.0, 3);

        // 1) CUSTOM + loop enabled + blank input -> blocked
        assertFalse(SceneMotionEditorState.isLinearLoopSaveAllowed(true, SceneLoopDistanceMode.CUSTOM, ""));
        assertFalse(SceneMotionEditorState.isLinearLoopSaveAllowed(true, SceneLoopDistanceMode.CUSTOM, "abc"));

        // 2) Switch to AUTO with blank disabled input -> save allowed, AUTO mode persisted, last valid distance kept
        assertTrue(SceneMotionEditorState.isLinearLoopSaveAllowed(true, SceneLoopDistanceMode.AUTO, ""));
        SceneLoopSettings autoSaved = SceneMotionEditorState.resolveLoopSettings(
                true, SceneLoopDistanceMode.AUTO, "", previous);
        assertTrue(autoSaved.isEnabled());
        assertEquals(SceneLoopDistanceMode.AUTO, autoSaved.getDistanceMode());
        assertEquals(72.0, autoSaved.getDistanceBlocks(), 1e-6);
        assertEquals(SceneLoopSettings.DEFAULT_COPIES, autoSaved.getCopies());

        // 3) Disable loop even in CUSTOM mode with blank input -> save allowed, enabled=false persisted, distance kept
        assertTrue(SceneMotionEditorState.isLinearLoopSaveAllowed(false, SceneLoopDistanceMode.CUSTOM, ""));
        SceneLoopSettings disabledSaved = SceneMotionEditorState.resolveLoopSettings(
                false, SceneLoopDistanceMode.CUSTOM, "", autoSaved);
        assertFalse(disabledSaved.isEnabled());
        assertEquals(SceneLoopDistanceMode.CUSTOM, disabledSaved.getDistanceMode());
        assertEquals(72.0, disabledSaved.getDistanceBlocks(), 1e-6);

        // 4) Re-enable loop in CUSTOM mode with blank input -> blocked again until valid distance entered
        assertFalse(SceneMotionEditorState.isLinearLoopSaveAllowed(true, SceneLoopDistanceMode.CUSTOM, ""));
        assertTrue(SceneMotionEditorState.isLinearLoopSaveAllowed(true, SceneLoopDistanceMode.CUSTOM, "96"));
        SceneLoopSettings updatedCustom = SceneMotionEditorState.resolveLoopSettings(
                true, SceneLoopDistanceMode.CUSTOM, "96", disabledSaved);
        assertTrue(updatedCustom.isEnabled());
        assertEquals(SceneLoopDistanceMode.CUSTOM, updatedCustom.getDistanceMode());
        assertEquals(96.0, updatedCustom.getDistanceBlocks(), 1e-6);
    }
}

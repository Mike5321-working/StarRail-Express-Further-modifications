package com.habitrain.core.client.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #53: pressing/dragging the kinetic UI BGM volume slider previews volume
 * immediately without swallowing the dirty-check on release, persists on release across restarts,
 * and avoids redundant writes when released at the original committed value.
 */
class ClientVisualPreferencesBgmVolumeTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        ClientVisualPreferences.resetForTest(null);
    }

    @Test
    void clickDragReleasePersistsAcrossRestartAndUnchangedReleaseSkipsWrite() {
        Path prefsFile = tempDir.resolve("client_visual_prefs.json");
        ClientVisualPreferences.resetForTest(prefsFile);

        float initial = ClientVisualPreferences.getKineticUiBgmVolume();
        assertEquals(1.0f, initial, 1e-6f);

        // 1) Click and drag preview updates live getter without writing to disk yet
        ClientVisualPreferences.previewKineticUiBgmVolume(0.40f);
        ClientVisualPreferences.previewKineticUiBgmVolume(0.73f);
        assertEquals(0.73f, ClientVisualPreferences.getKineticUiBgmVolume(), 1e-6f);
        assertFalse(ClientVisualPreferences.isDirtyForTest(), "Preview drag must not schedule disk writes");
        assertFalse(Files.exists(prefsFile), "Preview drag must not write prefs file prematurely");

        // 2) Releasing slider at 0.73f MUST mark dirty and persist on flush/restart!
        assertTrue(ClientVisualPreferences.setKineticUiBgmVolume(0.73f));
        assertTrue(ClientVisualPreferences.isDirtyForTest(), "Releasing at new volume after preview must mark dirty");
        ClientVisualPreferences.flushAndReloadForTest();
        assertTrue(Files.exists(prefsFile), "Persisted file must exist after release & flush");
        assertEquals(1, ClientVisualPreferences.writeCountForTest());
        assertEquals(0.73f, ClientVisualPreferences.getKineticUiBgmVolume(), 1e-6f,
                "Persisted BGM volume must survive restart/reload");

        // 3) Drag away and back to original committed 0.73f, then release -> NO redundant write!
        ClientVisualPreferences.previewKineticUiBgmVolume(0.20f);
        ClientVisualPreferences.previewKineticUiBgmVolume(0.73f);
        assertTrue(ClientVisualPreferences.setKineticUiBgmVolume(0.73f));
        assertFalse(ClientVisualPreferences.isDirtyForTest(),
                "Releasing at unchanged committed value must not schedule redundant disk write");
        ClientVisualPreferences.flushAndReloadForTest();
        assertEquals(1, ClientVisualPreferences.writeCountForTest(), "Write count must remain unchanged");
        assertEquals(0.73f, ClientVisualPreferences.getKineticUiBgmVolume(), 1e-6f);

        // 4) Single click-and-release at a new value (0.15f) persists across reload
        ClientVisualPreferences.previewKineticUiBgmVolume(0.15f);
        assertTrue(ClientVisualPreferences.setKineticUiBgmVolume(0.15f));
        ClientVisualPreferences.flushAndReloadForTest();
        assertEquals(2, ClientVisualPreferences.writeCountForTest());
        assertEquals(0.15f, ClientVisualPreferences.getKineticUiBgmVolume(), 1e-6f);
    }
}

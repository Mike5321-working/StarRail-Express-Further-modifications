package com.habitrain.core.client.gui.menu;

import com.google.gson.JsonParser;
import com.habitrain.core.client.config.ClientConfigSubmission;
import com.habitrain.core.network.ConfigUpdateScope;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ConfigUpdateContextTest {

    @Test
    void resetPreventsBackpackScopeFromLeakingIntoLaterConfigurationSaves() {
        ConfigUpdateContext.setCurrentScope(ConfigUpdateScope.BACKPACK_TASKS);
        ConfigUpdateContext.setCurrentSceneMapKey("map_b");

        ConfigUpdateContext.reset();

        assertEquals(ConfigUpdateScope.FULL_MOD_MENU, ConfigUpdateContext.currentScope());
        assertEquals("", ConfigUpdateContext.currentSceneMapKey());
    }

    @Test
    void explicitSessionPreservesScopeAndSceneMapKeyAcrossScreenReplacementAndReactivation() {
        // Screen A opens in ADMIN_SCENE_TOOL for map_a
        var screenASession = new ConfigUpdateContext.Session(ConfigUpdateScope.ADMIN_SCENE_TOOL, "map_a");
        ConfigUpdateContext.activate(screenASession);

        // Vote popup replaces Screen A, then Screen B opens in BACKPACK_TASKS and closes (resetting global context)
        var screenBSession = new ConfigUpdateContext.Session(ConfigUpdateScope.BACKPACK_TASKS, "");
        ConfigUpdateContext.activate(screenBSession);
        ConfigUpdateContext.reset();
        assertEquals(ConfigUpdateScope.FULL_MOD_MENU, ConfigUpdateContext.currentScope());
        assertEquals("", ConfigUpdateContext.currentSceneMapKey());

        // Even before Screen A's init() reactivates global context, saving with Screen A's explicit session
        // serializes ADMIN_SCENE_TOOL + map_a (never leaking FULL_MOD_MENU or Screen B's scope).
        String baseJson = "{\"sceneMotion\":{\"profiles\":{\"map_a\":{\"enabled\":false,\"speed\":4.0}}}}";
        String draftJson = "{\"sceneMotion\":{\"profiles\":{\"map_a\":{\"enabled\":true,\"speed\":8.0}}}}";
        var prep = ClientConfigSubmission.prepareWireRequest(
                baseJson, draftJson, 3L, screenASession.scope(), screenASession.sceneMapKey());
        assertNull(prep.immediateResult());
        assertNotNull(prep.wireJson());

        assertEquals(ConfigUpdateScope.ADMIN_SCENE_TOOL, ConfigUpdateScope.fromConfigJson(prep.wireJson()));
        assertEquals("map_a", ConfigUpdateScope.sceneMapKeyFromConfigJson(prep.wireJson()));
        var setObj = JsonParser.parseString(prep.wireJson()).getAsJsonObject()
                .getAsJsonObject("patch").getAsJsonObject("set");
        assertTrue(setObj.has("/sceneMotion/profiles/map_a/enabled"));
        assertTrue(setObj.has("/sceneMotion/profiles/map_a/speed"));

        // Reactivating Screen A restores global context as well (for child editors inheriting it)
        ConfigUpdateContext.activate(screenASession);
        assertEquals(ConfigUpdateScope.ADMIN_SCENE_TOOL, ConfigUpdateContext.currentScope());
        assertEquals("map_a", ConfigUpdateContext.currentSceneMapKey());
        ConfigUpdateContext.reset();
    }
}

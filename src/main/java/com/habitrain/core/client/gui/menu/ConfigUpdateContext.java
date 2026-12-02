package com.habitrain.core.client.gui.menu;

import com.habitrain.core.network.ConfigUpdateScope;
import org.jetbrains.annotations.Nullable;

/** Holds the access scope of the currently active configuration flow on the client. */
public final class ConfigUpdateContext {
    /** Immutable editing session ownership carried by a screen and its child editors. */
    public record Session(ConfigUpdateScope scope, String sceneMapKey) {
        public Session {
            scope = scope == null ? ConfigUpdateScope.FULL_MOD_MENU : scope;
            sceneMapKey = sceneMapKey == null ? "" : sceneMapKey.trim();
        }

        public Session withSceneMapKey(@Nullable String mapKey) {
            return new Session(scope, mapKey);
        }
    }

    private static volatile ConfigUpdateScope currentScope = ConfigUpdateScope.FULL_MOD_MENU;
    private static volatile String currentSceneMapKey = "";

    private ConfigUpdateContext() {}

    public static ConfigUpdateScope currentScope() {
        return currentScope;
    }

    public static void setCurrentScope(ConfigUpdateScope scope) {
        currentScope = scope == null ? ConfigUpdateScope.FULL_MOD_MENU : scope;
    }

    public static String currentSceneMapKey() {
        return currentSceneMapKey;
    }

    public static void setCurrentSceneMapKey(String mapKey) {
        currentSceneMapKey = mapKey == null ? "" : mapKey.trim();
    }

    public static Session current() {
        return new Session(currentScope, currentSceneMapKey);
    }

    public static void activate(@Nullable Session session) {
        if (session == null) {
            reset();
            return;
        }
        currentScope = session.scope();
        currentSceneMapKey = session.sceneMapKey();
    }

    public static void reset() {
        currentScope = ConfigUpdateScope.FULL_MOD_MENU;
        currentSceneMapKey = "";
    }
}

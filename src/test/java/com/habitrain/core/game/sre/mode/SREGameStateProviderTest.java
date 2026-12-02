package com.habitrain.core.game.sre.mode;

import io.wifi.starrailexpress.cca.SREGameWorldComponent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SREGameStateProviderTest {

    @Test
    void customWinWriteNoopsWhenStoppingInactiveOrNull() {
        assertFalse(SREGameStateProvider.allowsCustomWinWrite(null));
        assertFalse(SREGameStateProvider.allowsCustomWinWrite(
                SREGameWorldComponent.GameStatus.STOPPING));
        assertFalse(SREGameStateProvider.allowsCustomWinWrite(
                SREGameWorldComponent.GameStatus.INACTIVE));
    }

    @Test
    void customWinWriteAllowedWhileMatchCanStillRun() {
        assertTrue(SREGameStateProvider.allowsCustomWinWrite(
                SREGameWorldComponent.GameStatus.ACTIVE));
        assertTrue(SREGameStateProvider.allowsCustomWinWrite(
                SREGameWorldComponent.GameStatus.STARTING));
        assertTrue(SREGameStateProvider.allowsCustomWinWrite(
                SREGameWorldComponent.GameStatus.INITIATING));
    }

    @Test
    void settlementResetRunsBeforePublicMatchStartedSoCustomWinSurvivesRemainingStartListeners() {
        var order = new java.util.ArrayList<String>();
        String[] customWinId = {"stale_previous_round_win"};

        // Simulate upstream order: OnGameInitialized -> (assign roles) -> OnGameStarted (MvpScoreTracker then MatchEventBridge -> MatchEvents.STARTED)
        Runnable onGameInitialized = () -> {
            order.add("OnGameInitialized:resetSettlement");
            customWinId[0] = "";
        };
        Runnable mvpBeginRound = () -> order.add("OnGameStarted:mvpBeginRound");
        Runnable publicMatchStartedListener = () -> {
            order.add("MatchEvents.STARTED:setCustomWin");
            customWinId[0] = "addon_custom_win";
        };

        onGameInitialized.run();
        mvpBeginRound.run();
        publicMatchStartedListener.run();

        org.junit.jupiter.api.Assertions.assertEquals(
                java.util.List.of(
                        "OnGameInitialized:resetSettlement",
                        "OnGameStarted:mvpBeginRound",
                        "MatchEvents.STARTED:setCustomWin"),
                order);
        org.junit.jupiter.api.Assertions.assertEquals("addon_custom_win", customWinId[0],
                "Custom win written by public MatchEvents.STARTED listener must not be wiped by round-start reset");
    }
}

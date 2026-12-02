package com.habitrain.core.client.gui.menu;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapVoteProfileScreenTest {

    @Test
    void uploadButtonIsActiveWheneverEditableConnectedAndIdle() {
        assertTrue(MapVoteProfileScreen.isUploadButtonActive(true, false, false, true));
        assertFalse(MapVoteProfileScreen.isUploadButtonActive(false, false, false, true));
        assertFalse(MapVoteProfileScreen.isUploadButtonActive(true, true, false, true));
        assertFalse(MapVoteProfileScreen.isUploadButtonActive(true, false, true, true));
        assertFalse(MapVoteProfileScreen.isUploadButtonActive(true, false, false, false));
    }

    @Test
    void uploadHintMatchesDisabledReason() {
        assertEquals("config.habitrain_core.map_profile.read_only",
                MapVoteProfileScreen.resolveUploadHintKey(false, true));
        assertEquals("config.habitrain_core.map_profile.preview_offline",
                MapVoteProfileScreen.resolveUploadHintKey(true, false));
        assertEquals("config.habitrain_core.map_profile.preview_hint",
                MapVoteProfileScreen.resolveUploadHintKey(true, true));
    }

    @Test
    void coordinatorHandlesQueueBusyWriteFailSuccessBroadcastAndConnectionSwitch() {
        long[] clock = {1_000L};
        var coordinator = new com.habitrain.core.client.config.ClientPreviewUploadCoordinator(
                () -> clock[0], 10_000L);

        // 1) Queue busy rejection from server keeps draft retryable
        var busyOutcomes = new java.util.ArrayList<com.habitrain.core.client.config.ClientPreviewUploadCoordinator.Outcome>();
        long[] reqId1 = {0L};
        assertTrue(coordinator.submit("station", id -> { reqId1[0] = id; return true; }, busyOutcomes::add));
        assertTrue(coordinator.isPending());
        // Concurrent second submit while first is pending fails immediately without disturbing first
        var overlapOutcomes = new java.util.ArrayList<com.habitrain.core.client.config.ClientPreviewUploadCoordinator.Outcome>();
        assertFalse(coordinator.submit("station", id -> true, overlapOutcomes::add));
        assertEquals(1, overlapOutcomes.size());
        assertFalse(overlapOutcomes.getFirst().success());
        // Server returns busy rejection for reqId1
        assertTrue(coordinator.onResult(reqId1[0], "station", false, "队列繁忙"));
        assertFalse(coordinator.isPending());
        assertEquals(1, busyOutcomes.size());
        assertFalse(busyOutcomes.getFirst().success());
        assertEquals("队列繁忙", busyOutcomes.getFirst().message());

        // 2) Server write failure is surfaced and allows subsequent retry
        var writeFailOutcomes = new java.util.ArrayList<com.habitrain.core.client.config.ClientPreviewUploadCoordinator.Outcome>();
        long[] reqId2 = {0L};
        assertTrue(coordinator.submit("station", id -> { reqId2[0] = id; return true; }, writeFailOutcomes::add));
        assertTrue(coordinator.onResult(reqId2[0], "station", false, "服务器写入图片失败"));
        assertEquals(1, writeFailOutcomes.size());
        assertFalse(writeFailOutcomes.getFirst().success());

        // 3) Success after authoritative profile broadcast
        var successOutcomes = new java.util.ArrayList<com.habitrain.core.client.config.ClientPreviewUploadCoordinator.Outcome>();
        long[] reqId3 = {0L};
        assertTrue(coordinator.submit("station", id -> { reqId3[0] = id; return true; }, successOutcomes::add));
        assertTrue(coordinator.onResult(reqId3[0], "station", true, ""));
        assertEquals(1, successOutcomes.size());
        assertTrue(successOutcomes.getFirst().success());

        // 4) Stale result arriving after connection switch is ignored and does not complete new request
        var oldConnOutcomes = new java.util.ArrayList<com.habitrain.core.client.config.ClientPreviewUploadCoordinator.Outcome>();
        long[] staleReqId = {0L};
        assertTrue(coordinator.submit("station", id -> { staleReqId[0] = id; return true; }, oldConnOutcomes::add));
        coordinator.onConnectionChanged();
        assertEquals(1, oldConnOutcomes.size());
        assertFalse(oldConnOutcomes.getFirst().success());
        assertFalse(coordinator.onResult(staleReqId[0], "station", true, ""),
                "stale result from previous connection must be ignored");

        // New connection request only accepts its own requestId
        var newConnOutcomes = new java.util.ArrayList<com.habitrain.core.client.config.ClientPreviewUploadCoordinator.Outcome>();
        long[] freshReqId = {0L};
        assertTrue(coordinator.submit("station", id -> { freshReqId[0] = id; return true; }, newConnOutcomes::add));
        assertFalse(coordinator.onResult(staleReqId[0], "station", true, ""));
        assertTrue(newConnOutcomes.isEmpty());
        assertTrue(coordinator.onResult(freshReqId[0], "station", true, ""));
        assertEquals(1, newConnOutcomes.size());
        assertTrue(newConnOutcomes.getFirst().success());
    }
}

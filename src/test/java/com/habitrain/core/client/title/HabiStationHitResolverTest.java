package com.habitrain.core.client.title;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #24: asynchronous server/world list refreshes between render and click
 * must never connect to a different row or misroute the bottom "Edit" button into a data row.
 */
class HabiStationHitResolverTest {

    private static HabiStationHitResolver.Bounds row(int index) {
        return new HabiStationHitResolver.Bounds(100, 200 + index * 60, 400, 52);
    }

    @Test
    void insertingFirstRowBetweenRenderAndClickStillResolvesClickedServerNeverNewRow() {
        String idA = HabiStationHitResolver.serverIdentity(false, "a.example:25565", "Server A");
        String idB = HabiStationHitResolver.serverIdentity(false, "b.example:25565", "Server B");
        String idNew = HabiStationHitResolver.serverIdentity(false, "new.example:25565", "Inserted");

        List<HabiStationHitResolver.Hit> rendered = List.of(
                new HabiStationHitResolver.Hit(row(0), new HabiStationHitResolver.ServerItem(0, idA, "PAYLOAD_A", 1L)),
                new HabiStationHitResolver.Hit(row(1), new HabiStationHitResolver.ServerItem(1, idB, "PAYLOAD_B", 1L)),
                new HabiStationHitResolver.Hit(row(2), new HabiStationHitResolver.EditFallback(true, 2, 1L))
        );

        // Async refresh inserts idNew at index 0 -> live list is now [idNew, idA, idB] (version 2)
        var click = HabiStationHitResolver.resolveClick(150, 220, rendered, List.of(idNew, idA, idB), 2L, 0);
        assertNotNull(click);
        assertInstanceOf(HabiStationHitResolver.ServerItem.class, click.target());
        var server = (HabiStationHitResolver.ServerItem) click.target();
        assertEquals("PAYLOAD_A", server.payload(), "Must resolve to visible Server A, never inserted row");
        assertEquals(1, click.liveIndex(), "Live index should track Server A's shifted position");
    }

    @Test
    void deletingOrReplacingFirstRowRejectsStaleHitInsteadOfJoiningShiftedRow() {
        String idA = HabiStationHitResolver.serverIdentity(false, "a.example:25565", "Server A");
        String idB = HabiStationHitResolver.serverIdentity(false, "b.example:25565", "Server B");
        String idZ = HabiStationHitResolver.serverIdentity(false, "z.example:25565", "Server Z");

        List<HabiStationHitResolver.Hit> rendered = List.of(
                new HabiStationHitResolver.Hit(row(0), new HabiStationHitResolver.ServerItem(0, idA, "PAYLOAD_A", 1L)),
                new HabiStationHitResolver.Hit(row(1), new HabiStationHitResolver.ServerItem(1, idB, "PAYLOAD_B", 1L)),
                new HabiStationHitResolver.Hit(row(2), new HabiStationHitResolver.EditFallback(true, 2, 1L))
        );

        // Case 1: Server A deleted -> live list is [idB] (version 2)
        var afterDelete = HabiStationHitResolver.resolveClick(150, 220, rendered, List.of(idB), 2L, 0);
        assertNull(afterDelete, "Deleting first row must reject stale click instead of joining Server B");

        // Case 2: Server A replaced by Server Z -> live list is [idZ, idB] (version 3)
        var afterReplace = HabiStationHitResolver.resolveClick(150, 220, rendered, List.of(idZ, idB), 3L, 0);
        assertNull(afterReplace, "Replacing first row must reject stale click instead of joining Server Z");
    }

    @Test
    void clickingBottomEditButtonWhenListGrowsNeverJoinsNewlyArrivedRowAtOldEditIndex() {
        String w1 = HabiStationHitResolver.worldIdentity("world_alpha");
        String w2 = HabiStationHitResolver.worldIdentity("world_beta");

        // Rendered with 1 world -> Edit button rendered at index 1
        List<HabiStationHitResolver.Hit> rendered = List.of(
                new HabiStationHitResolver.Hit(row(0), new HabiStationHitResolver.WorldItem(0, w1, "WORLD_1", 5L)),
                new HabiStationHitResolver.Hit(row(1), new HabiStationHitResolver.EditFallback(false, 1, 5L))
        );

        // Before click, world_beta arrives -> live list is now [w1, w2] (size 2, index 1 is now world_beta!)
        var click = HabiStationHitResolver.resolveClick(150, 280, rendered, List.of(w1, w2), 6L, 0);
        assertNotNull(click);
        assertInstanceOf(HabiStationHitResolver.EditFallback.class, click.target(),
                "Clicking rendered Edit row must always open editor and never join world_beta");
        assertEquals(2, click.liveIndex(), "Edit live index tracks the bottom edit slot");
    }
}

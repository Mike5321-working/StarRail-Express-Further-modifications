package com.habitrain.core.network.replay;

import com.habitrain.core.api.match.replay.LastMatchReplay;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #48: ReplayTracks v2 encoder shares decoder dictionary limits
 * (MAX_V2_ITEM_DICT, MAX_V2_DISGUISE_DICT, MAX_V2_ITEM_UTF_LEN) and uncompressed size cap
 * (MAX_V2_UNCOMPRESSED) so any accepted published encoding always decodes cleanly.
 */
class ReplayTracksV2BudgetTest {

    @Test
    void oversizedItemAndDisguiseDictionariesAreThinnedOrClampedAndAlwaysDecodeCleanly() {
        int duration = 5000;
        List<LastMatchReplay.Sample> track = new ArrayList<>();
        // Create 4200 distinct item IDs (> 4096 decoder limit) & 1100 distinct disguises (> 1024 limit)
        // plus one >128 char item ID
        for (int i = 0; i < 4200; i++) {
            String item = (i == 0) ? ("mod:" + "x".repeat(200)) : ("mod:item_" + i);
            UUID disguise = i < 1100 ? new UUID(0x1000L, i + 1L) : null;
            track.add(new LastMatchReplay.Sample(
                    i,
                    new LastMatchReplay.Position((short) (i & 255), (short) 64, (short) (i & 127)),
                    (byte) (i & 127),
                    (byte) LastMatchReplay.ALIVE,
                    (byte) 0,
                    (byte) (i & 127),
                    LastMatchReplay.ACT_ON_GROUND,
                    0,
                    item,
                    "",
                    disguise
            ));
        }

        ReplayTracks.Encoding encoded = ReplayTracks.encodeV2WithStatus(
                List.of(track),
                duration,
                List.of(Collections.emptyNavigableSet()),
                ReplayTracks.MAX_V2_BYTES
        );
        assertNotNull(encoded);
        assertTrue(encoded.thinned(), "Oversized dictionaries must trigger thinning/clamping");
        assertTrue(encoded.bytes().length <= ReplayTracks.MAX_V2_BYTES);

        // Must decode cleanly with the official decoder without throwing IllegalArgumentException
        List<List<LastMatchReplay.Sample>> decoded = ReplayTracks.decode(encoded.bytes(), 1, duration);
        assertEquals(1, decoded.size());
        assertFalse(decoded.get(0).isEmpty());
    }
}

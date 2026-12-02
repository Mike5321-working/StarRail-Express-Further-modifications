package com.habitrain.core.game.sre.replay;

import com.habitrain.core.api.scene.model.SceneBounds;
import com.habitrain.core.network.replay.VisualFrames;
import com.habitrain.core.network.replay.VisualPackets;
import com.habitrain.core.network.replay.VisualTape;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for #49: multiple visual delta packets arriving for the same player within the
 * same server tick must merge field-by-field (latest camera/HUD/outlines wins) and preserve
 * END_VIEW ordering instead of dropping subsequent deltas.
 */
class MatchVisualRecorderMergeTest {

    private static byte[] validHudBytes(int marker) {
        return new VisualFrames.Hud(320 + marker, 180, List.of()).encode();
    }

    @Test
    void sameTickCameraHudAndOutlinesMergeFieldByFieldAndHonorEndViewOrder() throws Exception {
        UUID round = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        MatchVisualRecorder recorder = new MatchVisualRecorder(round, new SceneBounds(0, 0, 0, 32, 32, 32));

        byte[] cam1 = new VisualFrames.Camera(1, 64, 1, 10, 5, 70, false, false).encode();
        byte[] cam2 = new VisualFrames.Camera(2, 64, 2, 20, 8, 70, false, false).encode();
        byte[] hud = validHudBytes(42);
        byte[] outlines = new byte[2 + 20]; // count = 1 (0x0001) + 20 bytes
        outlines[0] = 0;
        outlines[1] = 1;
        outlines[2] = 99;

        // Tick 10: camera arrives first, HUD arrives second, updated camera third, outlines fourth — all same server tick!
        recorder.recordFrame(player, 10, new VisualPackets.Frame(round, cam1, new byte[0], new byte[0]));
        recorder.recordFrame(player, 10, new VisualPackets.Frame(round, new byte[0], hud, new byte[0]));
        recorder.recordFrame(player, 10, new VisualPackets.Frame(round, cam2, new byte[0], new byte[0]));
        recorder.recordFrame(player, 10, new VisualPackets.Frame(round, new byte[0], new byte[0], outlines));

        // Tick 11 arrives -> tick 10 pending fields flush; then tick 11 gets camera -> END_VIEW -> camera
        byte[] cam3 = new VisualFrames.Camera(3, 64, 3, 30, 0, 70, false, false).encode();
        byte[] cam4 = new VisualFrames.Camera(4, 64, 4, 40, 0, 70, false, false).encode();
        recorder.recordFrame(player, 11, new VisualPackets.Frame(round, cam3, new byte[0], new byte[0]));
        recorder.recordFrame(player, 11, new VisualPackets.Frame(round, new byte[0], new byte[0], new byte[0])); // END_VIEW
        recorder.recordFrame(player, 11, new VisualPackets.Frame(round, cam4, new byte[0], new byte[0]));
        recorder.flushAllPendingFrames();

        byte[] compressed = recorder.tape.compress(Set.of(player)).get(player);
        assertNotNull(compressed);
        List<VisualTape.Event> events = VisualTape.decode(compressed);

        // Tick 10: merged latest camera (cam2), HUD, and outlines all preserved
        List<VisualTape.Event> tick10 = events.stream().filter(e -> e.tick() == 10).toList();
        assertEquals(List.of(VisualTape.CAMERA, VisualTape.HUD, VisualTape.OUTLINES),
                tick10.stream().map(VisualTape.Event::kind).toList(),
                "Same-tick camera, HUD, and outlines deltas must all be preserved");
        assertArrayEquals(cam2, tick10.get(0).data(), "Latest camera update in tick must win");
        assertArrayEquals(hud, tick10.get(1).data(), "HUD delta in same tick must not be dropped");
        assertArrayEquals(outlines, tick10.get(2).data(), "Outlines delta in same tick must not be dropped");

        // Tick 11: cam3 committed before END_VIEW, then cam4 recorded after END_VIEW
        List<VisualTape.Event> tick11 = events.stream().filter(e -> e.tick() == 11).toList();
        assertEquals(List.of(VisualTape.CAMERA, VisualTape.END_VIEW, VisualTape.CAMERA),
                tick11.stream().map(VisualTape.Event::kind).toList());
        assertArrayEquals(cam3, tick11.get(0).data());
        assertArrayEquals(cam4, tick11.get(2).data());
    }
}

package com.habitrain.core.scene.client.replay;

import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.model.geom.builders.CubeDeformation;
import net.minecraft.client.model.geom.builders.LayerDefinition;
import net.minecraft.client.renderer.LightTexture;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplaySkinLayersTest {
    @Test
    void adjacentHatPixelsShareAnEdgeAndTransparentPixelsHaveNoGeometry() {
        byte[] alpha = new byte[64 * 64];
        alpha[10 * 64 + 41] = (byte) 255;
        alpha[10 * 64 + 42] = 100;
        var parts = ReplaySkinLayers.bake(model(false), alpha);

        assertEquals(8, parts.getFirst().size());
        assertTrue(parts.subList(1, parts.size()).stream().allMatch(java.util.List::isEmpty));
        assertEquals(2, parts.getFirst().stream().filter(quad -> quad.normal().z == -1).count());
        for (var quad : parts.getFirst()) {
            assertEquals(10.5f / 64, quad.v());
            assertTrue(quad.u() == 41.5f / 64 || quad.u() == 42.5f / 64);
        }
    }

    @Test
    void slimAndWideSleevesUseTheirOwnUvLayoutAndEveryPartFacesOutward() {
        byte[] alpha = new byte[64 * 64];
        alpha[38 * 64 + 47] = (byte) 255;
        var wideSleeve = ReplaySkinLayers.bake(model(false), alpha).get(2);
        var slimSleeve = ReplaySkinLayers.bake(model(true), alpha).get(2);
        assertEquals(-1.0f, wideSleeve.getFirst().normal().z);
        assertEquals(0.0f, slimSleeve.getFirst().normal().z);

        Arrays.fill(alpha, (byte) 255);
        for (boolean slim : new boolean[] {false, true}) {
            var parts = ReplaySkinLayers.bake(model(slim), alpha);
            assertEquals(6, parts.size());
            for (var part : parts) {
                assertTrue(!part.isEmpty());
                for (var quad : part) {
                    var winding = new Vector3f(quad.b()).sub(quad.a()).cross(new Vector3f(quad.c()).sub(quad.a()));
                    assertTrue(winding.dot(quad.normal()) > 0, "Reversed quad winding: " + quad);
                }
            }
        }
    }

    @Test
    void blackoutLiftsUnlitSurfacesWhileDimmingBrightLightmapEntries() {
        assertEquals(0xFF767676, ReplayBlackout.lightmapColor(0xFF000000));
        assertEquals(0xFFC0C0C0, ReplayBlackout.lightmapColor(0xFFFFFFFF));
        assertEquals(0x30C0769B, ReplayBlackout.lightmapColor(0x30FF0080));
        assertEquals(LightTexture.pack(12, 2),
                ReplayBlackout.withBlockLightFloor(LightTexture.pack(0, 2), ReplayBlackout.MIN_BLOCK_LIGHT));
        assertEquals(LightTexture.pack(15, 3),
                ReplayBlackout.withBlockLightFloor(LightTexture.pack(15, 3), ReplayBlackout.MIN_BLOCK_LIGHT));
    }

    private static PlayerModel<?> model(boolean slim) {
        return new PlayerModel<>(LayerDefinition.create(PlayerModel.createMesh(CubeDeformation.NONE, slim), 64, 64).bakeRoot(), slim);
    }
}

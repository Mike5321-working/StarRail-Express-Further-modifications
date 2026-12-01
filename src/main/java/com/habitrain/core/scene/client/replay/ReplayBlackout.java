package com.habitrain.core.scene.client.replay;

import net.minecraft.client.renderer.LightTexture;

/** Lighting for first-person replay frames inside a recorded blackout span. */
final class ReplayBlackout {
    static final int MIN_BLOCK_LIGHT = 12;
    static final int DIM_OVERLAY = 0x40000000;

    private static final int MIN_CHANNEL = 118;
    private static final int MAX_CHANNEL = 192;

    private ReplayBlackout() {}

    static int lightmapColor(int color) {
        return (color & 0xFF000000)
                | channel(color >>> 16) << 16
                | channel(color >>> 8) << 8
                | channel(color);
    }

    private static int channel(int color) {
        return MIN_CHANNEL + (color & 255) * (MAX_CHANNEL - MIN_CHANNEL) / 255;
    }

    static int withBlockLightFloor(int light, int minBlockLight) {
        return LightTexture.block(light) >= minBlockLight ? light
                : LightTexture.pack(minBlockLight, LightTexture.sky(light));
    }
}

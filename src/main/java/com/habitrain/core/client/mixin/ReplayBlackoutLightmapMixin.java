package com.habitrain.core.client.mixin;

import com.habitrain.core.scene.client.replay.ReplayForegroundWorld;
import net.minecraft.client.renderer.LightTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(LightTexture.class)
abstract class ReplayBlackoutLightmapMixin implements ReplayForegroundWorld.Lightmap {
    @Shadow private boolean updateLightTexture;

    @Override
    public void habitrain$invalidateLightmap() {
        updateLightTexture = true;
    }

    @ModifyArg(method = "updateLightTexture", index = 2,
            at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;setPixelRGBA(III)V"))
    private int habitrain$liftReplayBlackout(int color) {
        return ReplayForegroundWorld.blackoutLightColor(color);
    }
}

package com.habitrain.core.client.mixin;

import com.habitrain.core.scene.client.replay.ReplayForegroundWorld;
import com.habitrain.core.scene.client.replay.ReplaySkinLayers;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.player.PlayerRenderer;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LivingEntityRenderer.class)
abstract class ReplayPlayerSkinLayersMixin {
    @WrapOperation(method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/EntityModel;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V"))
    private void habitrain$renderReplaySkin(EntityModel<?> model, PoseStack stack, VertexConsumer vertices,
                                         int light, int overlay, int tint, Operation<Void> original,
                                         @Local(argsOnly = true) LivingEntity entity) {
        if (entity instanceof AbstractClientPlayer player && ReplayForegroundWorld.isRecordedActor(player)
                && model instanceof PlayerModel<?> playerModel && (Object) this instanceof PlayerRenderer renderer) {
            ReplaySkinLayers.render(playerModel, renderer.getTextureLocation(player),
                    player.getSkin().model() == PlayerSkin.Model.SLIM, stack, vertices, light, overlay, tint,
                    () -> original.call(model, stack, vertices, light, overlay, tint));
        } else {
            original.call(model, stack, vertices, light, overlay, tint);
        }
    }
}

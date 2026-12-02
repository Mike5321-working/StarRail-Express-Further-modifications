package com.habitrain.core.game.sre.mixin;

import com.habitrain.core.game.sre.replay.cold.ReplayColdProtocolSniffer;
import io.netty.channel.Channel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Installs {@link ReplayColdProtocolSniffer} at the front of each incoming Minecraft TCP channel
 * pipeline so HBRC v1 cold replay transfers can cleanly share the Minecraft server port without
 * interfering with Vanilla handshakes, Legacy Ping, or AutoModpack.
 *
 * <p>Must never reference {@code HabiTrainCore} during classloading/apply.</p>
 */
@Mixin(targets = "net.minecraft.server.network.ServerConnectionListener$1")
public abstract class ReplayColdPortMultiplexMixin {

    @Inject(method = "initChannel", at = @At("TAIL"))
    private void habitrain$attachColdReplaySniffer(Channel channel, CallbackInfo ci) {
        ReplayColdProtocolSniffer.attachToMinecraftChannel(channel);
    }
}

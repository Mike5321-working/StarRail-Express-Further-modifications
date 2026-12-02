package com.habitrain.core.game.sre.mixin;

import com.habitrain.core.config.ConfigManager;
import com.habitrain.core.config.MinigameConfigEntry;
import com.habitrain.core.game.sre.role.HabiRoundSession;
import com.habitrain.core.game.sre.task.MinigameRewardGuard;
import io.wifi.starrailexpress.cca.AreasWorldComponent;
import io.wifi.starrailexpress.cca.SREGameWorldComponent;
import io.wifi.starrailexpress.cca.SREPlayerMoodComponent;
import io.wifi.starrailexpress.cca.SREPlayerShopComponent;
import io.wifi.starrailexpress.game.GameUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "io.wifi.starrailexpress.cca.SREPlayerMinigameTaskComponent", remap = false)
public class MinigameRewardMixin {

    private static final Logger LOGGER = LoggerFactory.getLogger("MinigameReward");

    @Inject(
            method = "onMinigameBlockCompleted",
            at = @At("RETURN"),
            remap = false
    )
    private void habitrain$applyHabiRewards(ServerPlayer player,
                                            net.minecraft.core.BlockPos pos,
                                            int reward, String minigameId,
                                            CallbackInfoReturnable<Boolean> cir) {
        try {
            if (!Boolean.TRUE.equals(cir.getReturnValue())) return;
            if (player == null || pos == null || !(player.level() instanceof ServerLevel level)) return;
            boolean running = SREGameWorldComponent.KEY.get(level).isRunning();
            boolean questEnabled = AreasWorldComponent.KEY.get(level).areasSettings.minigameQuestEnabled;
            boolean eligible = !player.isSpectator() && GameUtils.isPlayerAliveAndSurvival(player);
            String roundId = HabiRoundSession.currentRoundId(level);
            if (!MinigameRewardGuard.tryClaim(
                    true, running, questEnabled, eligible,
                    level.dimension(), roundId, player.getUUID(), pos, minigameId, level.getGameTime())) {
                return;
            }
            MinigameConfigEntry entry = ConfigManager.getInstance().getMinigameConfig(minigameId);
            if (entry == null) return;

            if (entry.hasGoldReward) {
                SREPlayerShopComponent.KEY.maybeGet(player).ifPresent(shop -> {
                    shop.addToBalance(entry.goldReward);
                    LOGGER.info("[MinigameReward] 自定义金币奖励: {} 给 {} (小游戏={})",
                            entry.goldReward, player.getName().getString(), minigameId);
                });
            }
            if (entry.hasEmotionReward) {
                SREPlayerMoodComponent.KEY.maybeGet(player).ifPresent(mood -> {
                    mood.addMood(entry.emotionReward);
                    LOGGER.info("[MinigameReward] 自定义情绪奖励: {} 给 {} (小游戏={})",
                            String.format("%.2f", entry.emotionReward),
                            player.getName().getString(), minigameId);
                });
            }
        } catch (Exception e) {
            LOGGER.warn("[MinigameReward] 发放自定义奖励失败", e);
        }
    }
}
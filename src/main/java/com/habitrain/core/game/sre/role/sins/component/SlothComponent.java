package com.habitrain.core.game.sre.role.sins.component;

import com.habitrain.core.HabiTrainCore;
import com.habitrain.core.game.sre.role.HabiRoles;
import com.habitrain.core.game.sre.role.HabiRoundSession;
import com.habitrain.core.game.sre.role.sins.SevenSins;
import com.habitrain.core.game.sre.role.sins.win.SinVictoryHooks;
import com.habitrain.core.game.sre.role.sins.win.SlothWinPolicy;
import io.wifi.starrailexpress.api.RoleComponent;
import io.wifi.starrailexpress.api.RoleSkill;
import io.wifi.starrailexpress.cca.SREArmorPlayerComponent;
import io.wifi.starrailexpress.cca.SREGameWorldComponent;
import io.wifi.starrailexpress.cca.SREPlayerTaskComponent;
import io.wifi.starrailexpress.cca.SREPlayerMinigameTaskComponent;
import io.wifi.starrailexpress.game.GameConstants;
import com.habitrain.core.task.TaskManager;
import io.wifi.starrailexpress.game.GameUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.ladysnake.cca.api.v3.component.ComponentKey;
import org.ladysnake.cca.api.v3.component.ComponentRegistry;
import org.ladysnake.cca.api.v3.component.tick.ServerTickingComponent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 懒惰·贝露菲格露重做版。
 *
 * <p>组件挂在所有玩家身上：普通玩家保存睡觉任务次数、下一任务强制标记与被沉睡状态；
 * 懒惰本人额外负责技能和开局人数五分之一同时沉睡后的上床胜利判定。</p>
 */
public final class SlothComponent implements RoleComponent, ServerTickingComponent {
    public static final ComponentKey<SlothComponent> KEY =
            ComponentRegistry.getOrCreate(HabiTrainCore.id("sin_sloth"), SlothComponent.class);

    public static final double DROWSINESS_RADIUS = 5.0D;
    public static final int REQUIRED_SLEEP_TASKS = 2;

    private final Player player;

    private boolean forceNextSleepTask;
    private int completedSleepTasks;
    private volatile boolean inducedSleeping;
    private boolean inducedThisRound;
    private UUID inducedBySloth;
    private SlothReconnectStore.ReleaseReason releaseReason = SlothReconnectStore.ReleaseReason.NONE;
    private boolean slothWinTriggered;
    private double sleepX;
    private double sleepY;
    private double sleepZ;
    private float sleepYaw;
    private float sleepPitch;
    private BlockPos sleepPos = BlockPos.ZERO;
    private @Nullable String activeRoundId;

    public SlothComponent(Player player) {
        this.player = player;
    }

    @Override
    public Player getPlayer() {
        return player;
    }

    @Override
    public boolean shouldSyncWith(ServerPlayer recipient) {
        // Attackers also need the sleep flag to raycast the same body as the server.
        return recipient.level() == player.level();
    }

    @Override
    public void writeToSyncNbtWithPlayer(CompoundTag tag, HolderLookup.Provider registries,
                                       ServerPlayer recipient) {
        if (recipient == player) {
            writeToSyncNbt(tag, registries);
        } else {
            // Task progress and the identity of the Sloth remain private.
            tag.putBoolean("InducedSleeping", inducedSleeping);
        }
    }

    public boolean hasForcedSleepTask() {
        return forceNextSleepTask;
    }

    /** Release the lock only on successful sleep completion, never on assignment. */
    public boolean consumeForcedSleepTask() {
        if (!forceNextSleepTask) {
            return false;
        }
        forceNextSleepTask = false;
        saveRoundStateForCurrentPlayer();
        syncOwnerOnly();
        return true;
    }

    public int getCompletedSleepTasks() {
        return completedSleepTasks;
    }

    public SlothReconnectStore.ReleaseReason getReleaseReason() {
        return releaseReason;
    }

    public boolean isEligibleSleepTarget() {
        return SlothSleepPolicy.canInduce(completedSleepTasks, inducedSleeping, wasInducedThisRound());
    }

    private boolean wasInducedThisRound() {
        if (inducedThisRound) {
            return true;
        }
        if (player != null && player.level() instanceof ServerLevel level) {
            String roundId = activeRoundId != null ? activeRoundId : HabiRoundSession.currentRoundId(level);
            return SlothReconnectStore.wasInducedThisRound(level.dimension(), roundId, player.getUUID());
        }
        return false;
    }

    public static void resetRound(ServerLevel level) {
        if (level == null) return;
        SlothReconnectStore.resetRound(level.dimension());
        for (ServerPlayer participant : level.players()) {
            SlothReconnectStore.unmarkSleeping(participant.getUUID());
            KEY.get(participant).clear();
        }
    }

    public static void resetRoundDimension(@Nullable ResourceKey<Level> dimension) {
        SlothReconnectStore.resetRound(dimension);
    }

    public static void clearPlayerSnapshots(@Nullable UUID playerId) {
        SlothReconnectStore.clearPlayer(playerId);
    }

    public static void onPlayerDisconnect(UUID playerId) {
        SlothReconnectStore.unmarkSleeping(playerId);
    }

    public static void clearRuntimeState() {
        SlothReconnectStore.clearAll();
    }

    public boolean isInducedSleeping() {
        return inducedSleeping;
    }

    public UUID getInducedBySloth() {
        return inducedBySloth;
    }

    /** G skill: mark every other living player within five blocks. */
    public static boolean useDrowsiness(RoleSkill.RoleSkillContext ctx) {
        ServerPlayer self = ctx.player();
        if (self == null || self.isSpectator() || !(self.level() instanceof ServerLevel level)) {
            return false;
        }
        if (!canAct(self, level)) {
            return false;
        }

        double radiusSq = DROWSINESS_RADIUS * DROWSINESS_RADIUS;
        int affected = 0;
        for (ServerPlayer target : level.players()) {
            if (target == self || target.isSpectator() || target.distanceToSqr(self) > radiusSq) {
                continue;
            }
            try {
                if (!GameUtils.isPlayerAliveAndSurvival(target)) {
                    continue;
                }
                SlothComponent component = KEY.get(target);
                if (component.inducedSleeping || component.forceNextSleepTask) {
                    continue;
                }
                component.forceNextSleepTask = true;
                component.enforceForcedSleepTask(target);
                component.saveRoundStateForCurrentPlayer();
                component.syncOwnerOnly();
                target.displayClientMessage(
                        Component.translatable("message.habitrain_core.sin_sloth.task_forced"), true);
                affected++;
            } catch (Throwable t) {
                HabiTrainCore.LOGGER.warn("[Sloth] failed to force sleep task for {}",
                        target.getGameProfile().getName(), t);
            }
        }

        if (affected <= 0) {
            self.displayClientMessage(
                    Component.translatable("message.habitrain_core.sin_sloth.no_nearby_players"), true);
            return false;
        }
        self.displayClientMessage(
                Component.translatable("message.habitrain_core.sin_sloth.skill_success", affected), true);
        return true;
    }

    /** Replace all current task channels without completing/rewarding the displaced tasks. */
    private void enforceForcedSleepTask(ServerPlayer target) {
        SREPlayerTaskComponent tasks = SREPlayerTaskComponent.KEY.get(target);
        SREPlayerMinigameTaskComponent minigames = SREPlayerMinigameTaskComponent.KEY.get(target);
        TaskManager manager = TaskManager.getInstance();
        boolean alreadySleepingTask = tasks.tasks.size() == 1
                && tasks.tasks.get(SREPlayerTaskComponent.Task.SLEEP) instanceof SREPlayerTaskComponent.SleepTask;
        if (alreadySleepingTask && !tasks.parallelTaskGenerated
                && minigames.pendingMinigameTasks == 0 && minigames.sabotageMinigameId == null
                && manager.getActiveTask(target.getUUID()) == null) {
            return;
        }
        var existingSleep = tasks.tasks.get(SREPlayerTaskComponent.Task.SLEEP);
        target.closeContainer();
        manager.cancelAllTrackedTasks(target);
        org.agmas.noellesroles.scene.SceneTaskManager.clear(target);
        tasks.tasks.clear();
        tasks.tasks.put(SREPlayerTaskComponent.Task.SLEEP,
                existingSleep instanceof SREPlayerTaskComponent.SleepTask ? existingSleep
                        : new SREPlayerTaskComponent.SleepTask(GameConstants.SLEEP_TASK_DURATION));
        tasks.currentTaskAge = 0;
        tasks.parallelTaskGenerated = false;
        tasks.parallelTaskTypes.clear();
        tasks.sync();
        minigames.pendingMinigameTasks = 0;
        minigames.targetMinigameId = null;
        minigames.sabotageMinigameId = null;
        minigames.sync();
    }

    /** Called once by the centralized finish-quest path for every player's completed task. */
    public static void onAnyTaskFinished(Player taskPlayer, String quest) {
        if (!(taskPlayer instanceof ServerPlayer serverPlayer) || !isSleepQuest(quest)
                || !isRoundRunning(serverPlayer.serverLevel())
                || !GameUtils.isPlayerAliveAndSurvival(serverPlayer)
                || isSleepingSloth(serverPlayer)) {
            return;
        }
        try {
            SlothComponent component = KEY.get(serverPlayer);
            component.forceNextSleepTask = false;
            component.completedSleepTasks++;
            component.saveRoundStateForCurrentPlayer();
            component.syncOwnerOnly();
            if (component.completedSleepTasks == REQUIRED_SLEEP_TASKS) {
                serverPlayer.displayClientMessage(
                        Component.translatable("message.habitrain_core.sin_sloth.target_unlocked"), true);
            }
            HabiTrainCore.LOGGER.info("[Sloth] {} completed sleep task count={}",
                    serverPlayer.getGameProfile().getName(), component.completedSleepTasks);
        } catch (Throwable t) {
            HabiTrainCore.LOGGER.warn("[Sloth] sleep task completion tracking failed", t);
        }
    }

    private static boolean isSleepQuest(String quest) {
        if (quest == null || quest.isBlank()) {
            return false;
        }
        String normalized = quest.trim();
        int colon = normalized.indexOf(':');
        if (colon >= 0 && colon + 1 < normalized.length()) {
            normalized = normalized.substring(colon + 1);
        }
        return "sleep".equalsIgnoreCase(normalized);
    }

    /** Server-authoritative roster used by the backpack selector. */
    public static List<ServerPlayer> eligibleTargets(ServerPlayer sloth) {
        if (sloth == null || !(sloth.level() instanceof ServerLevel level) || !canAct(sloth, level)) {
            return List.of();
        }
        List<ServerPlayer> result = new ArrayList<>();
        for (ServerPlayer target : level.players()) {
            if (target == sloth || target.isSpectator()) {
                continue;
            }
            try {
                if (!GameUtils.isPlayerAliveAndSurvival(target)) {
                    continue;
                }
                SlothComponent component = KEY.get(target);
                if (component.isEligibleSleepTarget()) {
                    result.add(target);
                }
            } catch (Throwable ignored) {
            }
        }
        result.sort(Comparator.comparing(p -> p.getGameProfile().getName(), String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(result);
    }

    /** Validates the clicked roster entry again and puts that player into endless induced sleep. */
    public static boolean tryInduceSleep(ServerPlayer sloth, UUID targetId) {
        if (sloth == null || targetId == null || !(sloth.level() instanceof ServerLevel level)
                || !canAct(sloth, level)) {
            return false;
        }
        ServerPlayer target = level.getServer().getPlayerList().getPlayer(targetId);
        if (target == null || target == sloth || target.level() != level || target.isSpectator()) {
            sloth.displayClientMessage(
                    Component.translatable("message.habitrain_core.sin_sloth.target_invalid"), true);
            return false;
        }
        try {
            if (!GameUtils.isPlayerAliveAndSurvival(target)) {
                sloth.displayClientMessage(
                        Component.translatable("message.habitrain_core.sin_sloth.target_invalid"), true);
                return false;
            }
            SlothComponent component = KEY.get(target);
            if (!component.isEligibleSleepTarget()) {
                sloth.displayClientMessage(
                        Component.translatable("message.habitrain_core.sin_sloth.target_invalid"), true);
                return false;
            }
            component.enterInducedSleep(target, sloth);
            return true;
        } catch (Throwable t) {
            HabiTrainCore.LOGGER.warn("[Sloth] failed to induce sleep target={}", targetId, t);
            sloth.displayClientMessage(
                    Component.translatable("message.habitrain_core.sin_sloth.target_invalid"), true);
            return false;
        }
    }

    private void enterInducedSleep(ServerPlayer target, ServerPlayer sloth) {
        inducedThisRound = true;
        inducedSleeping = true;
        releaseReason = SlothReconnectStore.ReleaseReason.NONE;
        SlothReconnectStore.markSleeping(target.getUUID());
        inducedBySloth = sloth.getUUID();
        target.closeContainer();
        target.stopUsingItem();
        captureSleepAnchor(target);
        SREArmorPlayerComponent.KEY.get(target).addArmor();
        ensureSleepingPose(target);
        target.refreshDimensions();
        sleepX = target.getX();
        sleepY = target.getY();
        sleepZ = target.getZ();
        saveRoundStateForCurrentPlayer();
        sync();
        target.displayClientMessage(
                Component.translatable("message.habitrain_core.sin_sloth.enter_sleep"), true);
        sloth.displayClientMessage(
                Component.translatable("message.habitrain_core.sin_sloth.target_slept",
                        target.getGameProfile().getName()), true);
        HabiTrainCore.LOGGER.info("[Sloth] {} induced endless sleep on {}",
                sloth.getGameProfile().getName(), target.getGameProfile().getName());
    }

    /** Called after the granted armor layer is consumed by the upstream shield pipeline. */
    public static void onShieldBroken(Player victim) {
        if (!(victim instanceof ServerPlayer serverVictim)) {
            return;
        }
        try {
            SlothComponent component = KEY.get(serverVictim);
            if (component.inducedSleeping) {
                component.wakeFromShieldBreak(serverVictim);
            }
        } catch (Throwable t) {
            HabiTrainCore.LOGGER.warn("[Sloth] wake after shield break failed", t);
        }
    }

    private void wakeFromShieldBreak(ServerPlayer target) {
        inducedSleeping = false;
        releaseReason = SlothReconnectStore.ReleaseReason.SHIELD_BROKEN;
        SlothReconnectStore.unmarkSleeping(target.getUUID());
        inducedBySloth = null;
        target.stopSleeping();
        saveRoundStateForCurrentPlayer();
        sync();
        target.displayClientMessage(
                Component.translatable("message.habitrain_core.sin_sloth.wake_anger"), true);

        // Alert nearby players with sound and brief glowing without Noisemaker's shockwave knockback/stun.
        try {
            ServerLevel serverWorld = target.serverLevel();
            target.addEffect(new MobEffectInstance(MobEffects.GLOWING, 60, 0, false, false, true));
            serverWorld.playSound(null, target.blockPosition(),
                    SoundEvents.NOTE_BLOCK_HARP.value(), SoundSource.PLAYERS, 1.0F, 1.0F);
            double alertRadiusSq = 15.0D * 15.0D;
            for (ServerPlayer viewer : serverWorld.players()) {
                if (viewer != target && viewer.distanceToSqr(target) <= alertRadiusSq) {
                    viewer.displayClientMessage(
                            Component.translatable("message.noellesroles.noisemaker.ability_active"), true);
                    viewer.playNotifySound(SoundEvents.NOTE_BLOCK_HARP.value(), SoundSource.PLAYERS, 1.0F, 1.0F);
                }
            }
        } catch (Throwable t) {
            HabiTrainCore.LOGGER.warn("[Sloth] failed to trigger wake-up alert for {}",
                    target.getGameProfile().getName(), t);
        }
        HabiTrainCore.LOGGER.info("[Sloth] {} woke after shield break",
                target.getGameProfile().getName());
    }

    /** Thread-safe check for audio thread (SVC MicrophonePacketEvent). */
    public static boolean isSleepingSloth(UUID playerId) {
        return SlothReconnectStore.isSleeping(playerId);
    }

    /** Compatibility name retained for existing lock hooks; now means any induced sleeper. */
    public static boolean isSleepingSloth(Player target) {
        if (target == null) {
            return false;
        }
        if (SlothReconnectStore.isSleeping(target.getUUID())) {
            return true;
        }
        try {
            return KEY.get(target).inducedSleeping;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isSlothPlayer(ServerLevel level, ServerPlayer player) {
        if (level == null || player == null || SevenSins.SLOTH == null) {
            return false;
        }
        try {
            return HabiRoles.isHabiRole(player, SevenSins.SLOTH);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean canAct(ServerPlayer player, ServerLevel level) {
        return isRoundRunning(level) && isSlothPlayer(level, player)
                && GameUtils.isPlayerAliveAndSurvival(player) && !isSleepingSloth(player);
    }

    public static int countInducedSleepers(ServerLevel level, UUID slothId) {
        if (level == null || slothId == null) {
            return 0;
        }
        int count = 0;
        for (ServerPlayer candidate : level.players()) {
            try {
                SlothComponent component = KEY.get(candidate);
                if (component.inducedSleeping && slothId.equals(component.inducedBySloth)
                        && !candidate.isSpectator() && GameUtils.isPlayerAliveAndSurvival(candidate)) {
                    count++;
                }
            } catch (Throwable ignored) {
            }
        }
        return count;
    }

    @Override
    public void init() {
        clear();
    }

    /**
     * Same-round reconnect recovery for ALL players (both Sloth and induced-sleep targets):
     * restores sleep lock, caster, anchor pose, voice-thread index, and task counters if still
     * active in the same round, or marks {@link ReleaseReason#ELIMINATED} if already eliminated.
     */
    public void restoreOnReconnect(ServerPlayer sp, @Nullable String roundId) {
        if (sp == null || !(sp.level() instanceof ServerLevel level)) {
            return;
        }
        String effectiveRound = (roundId != null && !roundId.isBlank())
                ? roundId
                : HabiRoundSession.currentRoundId(level);
        boolean alive = !sp.isSpectator() && isAliveAndSurvivalSafe(sp);
        SlothReconnectStore.State restored = SlothReconnectStore.restoreOnReconnect(
                level.dimension(), effectiveRound, sp.getUUID(), alive);
        if (restored == null) {
            clear();
            return;
        }
        activeRoundId = effectiveRound;
        forceNextSleepTask = restored.forceNextSleepTask();
        completedSleepTasks = restored.completedSleepTasks();
        inducedThisRound = restored.inducedThisRound();
        inducedSleeping = restored.inducedSleeping();
        inducedBySloth = restored.inducedBySloth();
        releaseReason = restored.releaseReason();
        slothWinTriggered = restored.slothWinTriggered();
        sleepX = restored.sleepX();
        sleepY = restored.sleepY();
        sleepZ = restored.sleepZ();
        sleepYaw = restored.sleepYaw();
        sleepPitch = restored.sleepPitch();
        sleepPos = restored.sleepPos();

        if (inducedSleeping) {
            lockInducedSleeper(sp);
            sync();
        } else {
            if (sp.isSleeping() && releaseReason != SlothReconnectStore.ReleaseReason.NONE) {
                sp.stopSleeping();
            }
            sync();
        }
    }

    /** Clears only the Sloth caster's win flag when losing the Sloth role; preserves target sleep state. */
    public static void retireSlothRole(@Nullable Player player) {
        if (player == null) return;
        try {
            SlothComponent comp = KEY.get(player);
            if (comp.slothWinTriggered) {
                comp.slothWinTriggered = false;
                comp.saveRoundStateForCurrentPlayer();
                comp.syncOwnerOnly();
            }
        } catch (Throwable ignored) {
        }
    }

    private void saveRoundState(@Nullable ResourceKey<Level> dimension, @Nullable String roundId, @Nullable UUID playerId) {
        SlothReconnectStore.save(dimension, roundId, playerId,
                new SlothReconnectStore.State(
                        forceNextSleepTask,
                        completedSleepTasks,
                        inducedThisRound,
                        inducedSleeping,
                        inducedBySloth,
                        releaseReason,
                        slothWinTriggered,
                        sleepX,
                        sleepY,
                        sleepZ,
                        sleepYaw,
                        sleepPitch,
                        sleepPos == null ? BlockPos.ZERO : sleepPos));
    }

    private void saveRoundStateForCurrentPlayer() {
        if (player == null || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        String roundId = activeRoundId != null ? activeRoundId : HabiRoundSession.currentRoundId(level);
        if (roundId != null) {
            activeRoundId = roundId;
            saveRoundState(level.dimension(), roundId, player.getUUID());
        }
    }

    private static boolean isAliveAndSurvivalSafe(ServerPlayer sp) {
        try {
            return GameUtils.isPlayerAliveAndSurvival(sp);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void clear() {
        boolean wasSleeping = inducedSleeping;
        if (player != null) {
            SlothReconnectStore.unmarkSleeping(player.getUUID());
        }
        boolean dirty = wasSleeping || forceNextSleepTask || completedSleepTasks != 0
                || inducedThisRound || inducedBySloth != null || slothWinTriggered
                || releaseReason != SlothReconnectStore.ReleaseReason.NONE || activeRoundId != null
                || sleepX != 0.0D || sleepY != 0.0D || sleepZ != 0.0D
                || sleepYaw != 0.0F || sleepPitch != 0.0F || !BlockPos.ZERO.equals(sleepPos);
        if (!dirty) {
            return;
        }
        inducedSleeping = false;
        if (wasSleeping && player != null && player.isSleeping()) {
            player.stopSleeping();
        }
        forceNextSleepTask = false;
        completedSleepTasks = 0;
        inducedThisRound = false;
        inducedBySloth = null;
        releaseReason = SlothReconnectStore.ReleaseReason.NONE;
        slothWinTriggered = false;
        activeRoundId = null;
        sleepX = sleepY = sleepZ = 0.0D;
        sleepYaw = sleepPitch = 0.0F;
        sleepPos = BlockPos.ZERO;
        if (wasSleeping) {
            sync();
        } else {
            syncOwnerOnly();
        }
    }

    @Override
    public void serverTick() {
        if (!(player instanceof ServerPlayer self) || !(self.level() instanceof ServerLevel level)) {
            return;
        }

        if (!isRoundRunning(level)) {
            if (inducedSleeping || inducedThisRound || forceNextSleepTask || completedSleepTasks != 0 || slothWinTriggered) {
                clear();
            }
            return;
        }

        if (forceNextSleepTask && GameUtils.isPlayerAliveAndSurvival(self)) {
            enforceForcedSleepTask(self);
        }

        if (inducedSleeping) {
            if (!GameUtils.isPlayerAliveAndSurvival(self)) {
                releaseWithoutWakeAbility(self);
            } else {
                lockInducedSleeper(self);
            }
        }

        if (isSlothPlayer(level, self)) {
            checkSlothBedWin(self, level);
        }
    }

    private static boolean isRoundRunning(ServerLevel level) {
        try {
            SREGameWorldComponent game = SREGameWorldComponent.KEY.get(level);
            return game != null && game.isRunning();
        } catch (Throwable t) {
            return false;
        }
    }

    private void lockInducedSleeper(ServerPlayer self) {
        self.setDeltaMovement(Vec3.ZERO);
        self.hurtMarked = true;
        self.hasImpulse = true;
        try {
            self.setJumping(false);
        } catch (Throwable ignored) {
        }
        if (self.distanceToSqr(sleepX, sleepY, sleepZ) > 0.04D
                || self.getYRot() != sleepYaw || self.getXRot() != sleepPitch) {
            self.teleportTo(sleepX, sleepY, sleepZ);
            self.setYRot(sleepYaw);
            self.setXRot(sleepPitch);
        }
        ensureSleepingPose(self);
    }

    private void ensureSleepingPose(ServerPlayer self) {
        if (!self.isSleeping()) {
            self.startSleeping(sleepPos);
        }
    }

    private void releaseWithoutWakeAbility(ServerPlayer self) {
        inducedSleeping = false;
        releaseReason = SlothReconnectStore.ReleaseReason.ELIMINATED;
        SlothReconnectStore.unmarkSleeping(self.getUUID());
        inducedBySloth = null;
        if (self.isSleeping()) {
            self.stopSleeping();
        }
        saveRoundStateForCurrentPlayer();
        sync();
    }

    private void checkSlothBedWin(ServerPlayer self, ServerLevel level) {
        if (slothWinTriggered || self.isSpectator() || inducedSleeping || !isLyingInRealBed(self, level)) {
            return;
        }
        int sleepers = countInducedSleepers(level, self.getUUID());
        if (!SlothWinPolicy.shouldDeclare(sleepers, GreedComponent.resolveStartPlayers(level), true,
                GameUtils.isPlayerAliveAndSurvival(self), slothWinTriggered)) {
            return;
        }

        slothWinTriggered = true;
        saveRoundStateForCurrentPlayer();
        syncOwnerOnly();
        self.displayClientMessage(
                Component.translatable("message.habitrain_core.sin_sloth.win_ready"), true);
        SinVictoryHooks.triggerSlothWin(level, self);
    }

    private static boolean isLyingInRealBed(ServerPlayer self, ServerLevel level) {
        if (!self.isSleeping()) {
            return false;
        }
        return self.getSleepingPos()
                .map(pos -> level.getBlockState(pos).is(BlockTags.BEDS))
                .orElse(false);
    }

    private void captureSleepAnchor(ServerPlayer self) {
        sleepX = self.getX();
        sleepY = self.getY();
        sleepZ = self.getZ();
        sleepYaw = self.getYRot();
        sleepPitch = self.getXRot();
        sleepPos = self.blockPosition();
    }

    private void sync() {
        try {
            KEY.sync(player);
        } catch (Throwable ignored) {
        }
    }

    private void syncOwnerOnly() {
        try {
            if (player instanceof ServerPlayer sp) {
                KEY.syncWith(sp, (org.ladysnake.cca.api.v3.component.ComponentProvider) (Object) player);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void writeToSyncNbt(@NotNull CompoundTag tag, HolderLookup.Provider registryLookup) {
        tag.putBoolean("ForceNextSleepTask", forceNextSleepTask);
        tag.putInt("CompletedSleepTasks", completedSleepTasks);
        tag.putBoolean("InducedSleeping", inducedSleeping);
        tag.putBoolean("InducedThisRound", wasInducedThisRound());
        if (inducedBySloth != null) {
            tag.putUUID("InducedBySloth", inducedBySloth);
        }
        tag.putBoolean("SlothWinTriggered", slothWinTriggered);
        tag.putDouble("SleepX", sleepX);
        tag.putDouble("SleepY", sleepY);
        tag.putDouble("SleepZ", sleepZ);
        tag.putFloat("SleepYaw", sleepYaw);
        tag.putFloat("SleepPitch", sleepPitch);
        tag.putLong("SleepPos", sleepPos.asLong());
    }

    @Override
    public void readFromSyncNbt(@NotNull CompoundTag tag, HolderLookup.Provider registryLookup) {
        boolean wasSleeping = inducedSleeping;
        forceNextSleepTask = tag.getBoolean("ForceNextSleepTask");
        completedSleepTasks = tag.getInt("CompletedSleepTasks");
        inducedSleeping = tag.getBoolean("InducedSleeping");
        inducedThisRound = tag.getBoolean("InducedThisRound");
        inducedBySloth = tag.hasUUID("InducedBySloth") ? tag.getUUID("InducedBySloth") : null;
        slothWinTriggered = tag.getBoolean("SlothWinTriggered");
        sleepX = tag.getDouble("SleepX");
        sleepY = tag.getDouble("SleepY");
        sleepZ = tag.getDouble("SleepZ");
        sleepYaw = tag.getFloat("SleepYaw");
        sleepPitch = tag.getFloat("SleepPitch");
        sleepPos = tag.contains("SleepPos") ? BlockPos.of(tag.getLong("SleepPos")) : BlockPos.ZERO;
        // Pose and CCA packets can arrive in either order; refresh after the flag changes too.
        if (wasSleeping != inducedSleeping) player.refreshDimensions();
    }

    @Override
    public void writeToNbt(@NotNull CompoundTag tag, HolderLookup.Provider registryLookup) {
        // Round-local state only.
    }

    @Override
    public void readFromNbt(@NotNull CompoundTag tag, HolderLookup.Provider registryLookup) {
        // Ignore stale playerdata from older role implementations.
    }
}

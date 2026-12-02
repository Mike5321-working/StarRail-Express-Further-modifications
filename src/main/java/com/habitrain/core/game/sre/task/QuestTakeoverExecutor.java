package com.habitrain.core.game.sre.task;

import com.habitrain.core.internal.FailurePolicy;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pure isolated takeover runner for {@code RoleMethodDispatcherMixin} quest completion branches.
 *
 * <p>Callers cancel the upstream {@code RoleMethodDispatcher.callOnFinishQuest} BEFORE entering
 * {@link #execute} so once the first side effect runs, provider exceptions from
 * {@code role.onFinishQuest} can never fall through and double-commit XP or balance.</p>
 */
public final class QuestTakeoverExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger("habitrain_core|QuestTakeover");

    private QuestTakeoverExecutor() {}

    public static void execute(
            @Nullable Runnable recordProgression,
            @Nullable Runnable applyBalance,
            @Nullable Runnable roleCallback,
            @Nullable Runnable mimeDiscount,
            @Nullable Runnable postEffects,
            String label) {
        if (recordProgression != null) {
            try {
                recordProgression.run();
            } catch (Throwable t) {
                FailurePolicy.rethrowIfFatal(t);
                LOGGER.error("[Reward] {} 进度记录失败", label, t);
            }
        }
        if (applyBalance != null) {
            try {
                applyBalance.run();
            } catch (Throwable t) {
                FailurePolicy.rethrowIfFatal(t);
                LOGGER.error("[Reward] {} 金币发放失败", label, t);
            }
        }
        if (roleCallback != null) {
            try {
                roleCallback.run();
            } catch (Throwable t) {
                FailurePolicy.rethrowIfFatal(t);
                LOGGER.error("[Reward] {} 角色 onFinishQuest 回调异常（已隔离，不再重复进入上游奖励）", label, t);
            }
        }
        if (mimeDiscount != null) {
            try {
                mimeDiscount.run();
            } catch (Throwable t) {
                FailurePolicy.rethrowIfFatal(t);
                LOGGER.warn("[Reward] 默剧杀手折扣累计失败", t);
            }
        }
        if (postEffects != null) {
            try {
                postEffects.run();
            } catch (Throwable t) {
                FailurePolicy.rethrowIfFatal(t);
                LOGGER.error("[Reward] {} 后置任务效果执行失败", label, t);
            }
        }
    }
}

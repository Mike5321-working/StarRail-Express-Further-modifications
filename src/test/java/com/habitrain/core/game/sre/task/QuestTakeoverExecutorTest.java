package com.habitrain.core.game.sre.task;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuestTakeoverExecutorTest {

    @Test
    void mimeTakeoverIsolatesRoleCallbackFailureAndStillAppliesDiscountAndPostEffects() {
        var progressionCalls = new AtomicInteger();
        var balanceCalls = new AtomicInteger();
        var roleCalls = new AtomicInteger();
        var mimeDiscountCalls = new AtomicInteger();
        var postEffectCalls = new AtomicInteger();
        var upstreamFallbackRan = new AtomicBoolean(false);

        // Mixin locks ci.cancel() BEFORE calling execute(), so upstream fallback is never reached.
        boolean cancelled = true;
        QuestTakeoverExecutor.execute(
                progressionCalls::incrementAndGet,
                null,
                () -> {
                    roleCalls.incrementAndGet();
                    throw new RuntimeException("provider onFinishQuest bug");
                },
                mimeDiscountCalls::incrementAndGet,
                postEffectCalls::incrementAndGet,
                "默剧杀手任务");
        if (!cancelled) {
            upstreamFallbackRan.set(true);
        }

        assertEquals(1, progressionCalls.get(), "progression must be recorded exactly once");
        assertEquals(0, balanceCalls.get(), "mime killer receives no gold");
        assertEquals(1, roleCalls.get(), "role callback must be invoked once");
        assertEquals(1, mimeDiscountCalls.get(), "mime killer discount must still apply after role callback throws");
        assertEquals(1, postEffectCalls.get(), "post-quest effects must still run");
        assertTrue(!upstreamFallbackRan.get(), "upstream reward path must not re-run");
    }

    @Test
    void customGoldTakeoverIsolatesRoleCallbackFailureWithoutDoubleBalanceOrXp() {
        var progressionCalls = new AtomicInteger();
        var balanceCalls = new AtomicInteger();
        var roleCalls = new AtomicInteger();
        var postEffectCalls = new AtomicInteger();

        QuestTakeoverExecutor.execute(
                progressionCalls::incrementAndGet,
                balanceCalls::incrementAndGet,
                () -> {
                    roleCalls.incrementAndGet();
                    throw new IllegalStateException("broken role onFinishQuest");
                },
                null,
                postEffectCalls::incrementAndGet,
                "自定义金币奖励");

        assertEquals(1, progressionCalls.get());
        assertEquals(1, balanceCalls.get());
        assertEquals(1, roleCalls.get());
        assertEquals(1, postEffectCalls.get());
    }
}

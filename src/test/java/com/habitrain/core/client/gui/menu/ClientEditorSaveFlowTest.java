package com.habitrain.core.client.gui.menu;

import com.habitrain.core.config.ConfigSaveResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #21: remote editors must distinguish BUSY (an earlier request in flight),
 * SUBMITTING (this draft sent and awaiting server confirmation), and SAVED/NO_CHANGE (confirmed).
 */
class ClientEditorSaveFlowTest {

    @Test
    void delayedAckFromInstantToggleKeepsEditorOpenUntilSecondDraftIsSubmittedAndConfirmed() {
        // Simulated client submission channel with a single in-flight slot (matching ClientConfigSubmission)
        AtomicReference<String> pendingRequestId = new AtomicReference<>();
        AtomicReference<Consumer<ConfigSaveResult>> pendingCallback = new AtomicReference<>();
        AtomicReference<String> pendingDraft = new AtomicReference<>();
        AtomicReference<String> serverAuthoritative = new AtomicReference<>("enabled=true,gold=0");
        List<String> sentPayloads = new ArrayList<>();

        // Step 1: Instant toggle triggers request #1 (still in flight — delayed server ack!)
        String clientDraft = "enabled=false,gold=0";
        pendingRequestId.set("req-1");
        pendingDraft.set(clientDraft);
        sentPayloads.add(clientDraft);

        // Step 2: User edits text field (gold=50) and clicks "Save & Return" while req-1 is still pending
        clientDraft = "enabled=false,gold=50";
        final String draftAtSecondClick = clientDraft;
        ClientEditorSaveFlow flow = new ClientEditorSaveFlow();
        AtomicBoolean closed = new AtomicBoolean(false);
        List<ConfigSaveResult> rejected = new ArrayList<>();

        boolean syncClosed = flow.saveAndClose(
                () -> {
                    if (pendingRequestId.get() != null) {
                        return ConfigSaveResult.busy("正在等待上一项服务器配置确认，请稍后再次保存");
                    }
                    pendingRequestId.set("req-2");
                    pendingDraft.set(draftAtSecondClick);
                    sentPayloads.add(draftAtSecondClick);
                    return new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "正在提交服务器配置");
                },
                cb -> {
                    assertNull(pendingCallback.get(), "Must not overwrite another request's callback");
                    pendingCallback.set(cb);
                },
                () -> true,
                () -> closed.set(true),
                rejected::add
        );

        assertFalse(syncClosed, "BUSY must not close synchronously");
        assertFalse(closed.get(), "Editor must remain open while earlier instant-toggle request is pending");
        assertFalse(flow.isWaitingForAck(), "Editor must not attach its close callback to req-1");
        assertEquals(1, sentPayloads.size(), "BUSY must not send a second overlapping packet");
        assertEquals(1, rejected.size());
        assertEquals(ConfigSaveResult.Status.BUSY, rejected.get(0).status());

        // Step 3: Delayed ack for req-1 arrives (server confirms enabled=false, gold=0); editor stays open!
        serverAuthoritative.set(pendingDraft.get());
        pendingRequestId.set(null);
        Consumer<ConfigSaveResult> cb1 = pendingCallback.getAndSet(null);
        if (cb1 != null) cb1.accept(ConfigSaveResult.saved());
        assertFalse(closed.get(), "Completion of req-1 must NOT close editor for unsent text field edits");
        assertEquals("enabled=false,gold=0", serverAuthoritative.get());

        // Step 4: User clicks "Save & Return" again — now req-2 is actually sent with gold=50!
        boolean secondClosed = flow.saveAndClose(
                () -> {
                    if (pendingRequestId.get() != null) {
                        return ConfigSaveResult.busy("busy");
                    }
                    pendingRequestId.set("req-2");
                    pendingDraft.set(draftAtSecondClick);
                    sentPayloads.add(draftAtSecondClick);
                    return new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "正在提交服务器配置");
                },
                pendingCallback::set,
                () -> true,
                () -> closed.set(true),
                rejected::add
        );

        assertFalse(secondClosed, "Remote submit must wait for req-2 confirmation before closing");
        assertFalse(closed.get(), "Editor must stay open while req-2 is in flight");
        assertTrue(flow.isWaitingForAck());
        assertEquals(2, sentPayloads.size());
        assertEquals("enabled=false,gold=50", sentPayloads.get(1));

        // Step 5: Server confirms req-2 -> editor closes and final server value has BOTH edits!
        serverAuthoritative.set(pendingDraft.get());
        pendingRequestId.set(null);
        pendingCallback.getAndSet(null).accept(ConfigSaveResult.saved());

        assertTrue(closed.get(), "Editor should close once req-2 is confirmed saved");
        assertFalse(flow.isWaitingForAck());
        assertEquals("enabled=false,gold=50", serverAuthoritative.get());
    }

    @Test
    void conflictFailureAndTimeoutKeepEditorOpenAndRetryable() {
        ClientEditorSaveFlow flow = new ClientEditorSaveFlow();
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicInteger rejections = new AtomicInteger();
        AtomicReference<Consumer<ConfigSaveResult>> callback = new AtomicReference<>();

        // Attempt 1 -> server replies CONFLICT
        flow.saveAndClose(
                () -> new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "submitting"),
                callback::set,
                () -> true,
                () -> closed.set(true),
                r -> rejections.incrementAndGet()
        );
        callback.getAndSet(null).accept(new ConfigSaveResult(ConfigSaveResult.Status.CONFLICT, "conflict"));
        assertFalse(closed.get());
        assertFalse(flow.isWaitingForAck());
        assertEquals(1, rejections.get());

        // Attempt 2 -> timeout / FAILED
        flow.saveAndClose(
                () -> new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "submitting"),
                callback::set,
                () -> true,
                () -> closed.set(true),
                r -> rejections.incrementAndGet()
        );
        callback.getAndSet(null).accept(ConfigSaveResult.failed("timeout"));
        assertFalse(closed.get());
        assertFalse(flow.isWaitingForAck());
        assertEquals(2, rejections.get());

        // Attempt 3 -> local/synchronous SAVED closes immediately
        boolean syncClosed = flow.saveAndClose(
                ConfigSaveResult::saved,
                cb -> fail("Synchronous SAVED should not register async completion"),
                () -> true,
                () -> closed.set(true),
                r -> rejections.incrementAndGet()
        );
        assertTrue(syncClosed);
        assertTrue(closed.get());
    }
}

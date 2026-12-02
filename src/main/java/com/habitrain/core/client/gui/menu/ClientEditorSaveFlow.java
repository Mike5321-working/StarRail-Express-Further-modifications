package com.habitrain.core.client.gui.menu;

import com.habitrain.core.config.ConfigSaveResult;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Coordinates editor "Save &amp; Return" flows so remote editors only close after THIS submission
 * is confirmed by the server (or completed synchronously locally).
 *
 * <p>Distinguishes three non-error outcomes:
 * <ul>
 *     <li>{@link ConfigSaveResult.Status#SAVED} / {@link ConfigSaveResult.Status#NO_CHANGE}: close immediately.</li>
 *     <li>{@link ConfigSaveResult.Status#SUBMITTING}: a brand-new in-flight request was created for this draft;
 *     keep the editor open until its server confirmation arrives, then close only on success.</li>
 *     <li>{@link ConfigSaveResult.Status#BUSY}: an earlier unrelated request is still in flight and this draft
 *     was NOT sent; keep the editor open and retryable without attaching to the earlier request.</li>
 * </ul>
 */
public final class ClientEditorSaveFlow {
    private boolean waitingForAck;
    private long generation;

    public boolean isWaitingForAck() {
        return waitingForAck;
    }

    /** Cancels any pending close callback (e.g. when the user leaves the editor screen manually). */
    public void invalidate() {
        generation++;
        waitingForAck = false;
    }

    /**
     * Executes a save action and closes only when THIS save succeeds.
     *
     * @return {@code true} if the editor closed synchronously, {@code false} if staying open
     *         (waiting for server ack, busy with an earlier request, or failed/conflicted)
     */
    public boolean saveAndClose(Supplier<ConfigSaveResult> saveAction,
                                Consumer<Consumer<ConfigSaveResult>> registerCompletion,
                                BooleanSupplier stillActive,
                                Runnable onConfirmedClose,
                                @Nullable Consumer<ConfigSaveResult> onNotSaved) {
        Objects.requireNonNull(saveAction, "saveAction");
        Objects.requireNonNull(registerCompletion, "registerCompletion");
        Objects.requireNonNull(stillActive, "stillActive");
        Objects.requireNonNull(onConfirmedClose, "onConfirmedClose");
        if (waitingForAck) {
            return false;
        }
        ConfigSaveResult result = saveAction.get();
        if (result == null) {
            return false;
        }
        if (result.successful()) {
            onConfirmedClose.run();
            return true;
        }
        if (result.submitted()) {
            waitingForAck = true;
            long token = ++generation;
            registerCompletion.accept(confirmed -> {
                if (token != generation) {
                    return;
                }
                waitingForAck = false;
                if (!stillActive.getAsBoolean()) {
                    return;
                }
                if (confirmed != null && confirmed.successful()) {
                    onConfirmedClose.run();
                } else if (onNotSaved != null && confirmed != null) {
                    onNotSaved.accept(confirmed);
                }
            });
            return false;
        }
        // BUSY / CONFLICT / FAILED: keep editor open with the user's draft intact for retry.
        if (onNotSaved != null) {
            onNotSaved.accept(result);
        }
        return false;
    }
}

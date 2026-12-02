package com.habitrain.core.client.config;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;

/**
 * Request-correlated client coordinator for map preview uploads.
 *
 * <p>Pure Java (no Minecraft client static hooks) so unit tests can directly verify
 * busy rejections, write failures, authoritative success broadcasts, timeouts, and stale
 * server replies arriving after a connection switch.</p>
 */
public final class ClientPreviewUploadCoordinator {

    public static final long DEFAULT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(20);

    public record Outcome(boolean success, String message) {
        public Outcome {
            message = message == null ? "" : message;
        }
    }

    private record Pending(long requestId, long connectionGeneration, String mapId,
                           long startedAtNanos, Consumer<Outcome> callback) {}

    private static final ClientPreviewUploadCoordinator INSTANCE =
            new ClientPreviewUploadCoordinator(System::nanoTime, DEFAULT_TIMEOUT_NANOS);

    public static ClientPreviewUploadCoordinator getInstance() {
        return INSTANCE;
    }

    private final LongSupplier clock;
    private final long timeoutNanos;
    private long nextRequestId;
    private long connectionGeneration = 1L;
    private Pending pending;

    public ClientPreviewUploadCoordinator(LongSupplier clock, long timeoutNanos) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timeoutNanos = Math.max(1L, timeoutNanos);
    }

    public synchronized boolean isPending() {
        return pending != null;
    }

    public synchronized long connectionGeneration() {
        return connectionGeneration;
    }

    /**
     * Submits a preview upload request and binds {@code callback} to its correlated {@code requestId}.
     * If another upload is in flight or {@code sender} fails/throws, returns {@code false} and invokes
     * {@code callback} synchronously with a failure outcome without leaving a stuck pending slot.
     */
    public boolean submit(String mapId, LongPredicate sender, Consumer<Outcome> callback) {
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(callback, "callback");
        long requestId;
        long connGen;
        synchronized (this) {
            if (pending != null) {
                callback.accept(new Outcome(false, "已有预览图上传正在进行，请稍候"));
                return false;
            }
            requestId = ++nextRequestId;
            connGen = connectionGeneration;
            pending = new Pending(requestId, connGen, mapId == null ? "" : mapId, clock.getAsLong(), callback);
        }
        boolean sent;
        String sendError = null;
        try {
            sent = sender.test(requestId);
        } catch (RuntimeException error) {
            sent = false;
            sendError = error.getMessage();
        }
        if (!sent) {
            Pending cleared = null;
            synchronized (this) {
                if (pending != null && pending.requestId == requestId && pending.connectionGeneration == connGen) {
                    cleared = pending;
                    pending = null;
                }
            }
            if (cleared != null) {
                String msg = (sendError != null && !sendError.isBlank())
                        ? "预览图发送失败：" + sendError : "当前未连接到服务器，无法上传预览图";
                cleared.callback.accept(new Outcome(false, msg));
            }
            return false;
        }
        return true;
    }

    /** Delivers a server confirmation only if it matches the active request and current connection generation. */
    public boolean onResult(long requestId, String mapId, boolean success, String message) {
        Pending matched;
        synchronized (this) {
            if (pending == null
                    || pending.requestId != requestId
                    || pending.connectionGeneration != connectionGeneration) {
                return false;
            }
            if (mapId != null && !mapId.isEmpty() && !pending.mapId.isEmpty()
                    && !pending.mapId.equals(mapId)) {
                return false;
            }
            matched = pending;
            pending = null;
        }
        matched.callback.accept(new Outcome(success, message));
        return true;
    }

    /** Invalidates any in-flight request when switching servers or disconnecting so stale replies are ignored. */
    public void onConnectionChanged() {
        Pending stale;
        synchronized (this) {
            connectionGeneration++;
            stale = pending;
            pending = null;
        }
        if (stale != null) {
            stale.callback.accept(new Outcome(false, "连接已切换或断开，预览图上传未确认"));
        }
    }

    /** Fails an unresponsive upload after {@link #timeoutNanos} so the editor can retry. */
    public void tickTimeout() {
        Pending timedOut = null;
        long now = clock.getAsLong();
        synchronized (this) {
            if (pending != null && now - pending.startedAtNanos >= timeoutNanos) {
                timedOut = pending;
                pending = null;
            }
        }
        if (timedOut != null) {
            timedOut.callback.accept(new Outcome(false, "服务器未确认预览图上传，草稿已保留，请稍后重试"));
        }
    }

    public synchronized void resetForTests() {
        pending = null;
        nextRequestId = 0L;
        connectionGeneration = 1L;
    }
}

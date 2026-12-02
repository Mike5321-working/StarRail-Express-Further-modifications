package com.habitrain.core.scene.client;

import com.habitrain.core.scene.network.SceneAssetChunkRequestC2S;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 有界窗口的调度契约。
 *
 * <p>这批断言固定的是报告 §3.3 的修复点：请求推进不再依赖写盘确认（因此每片少一次
 * 客户端线程跳转），以及整窗回退在超时/BUSY/写失败下都不会把链路卡死。</p>
 */
class SceneAssetDownloadQueueWindowTest {
    private static final String HASH_A = "a".repeat(64);
    private static final String HASH_B = "b".repeat(64);
    private static final long CHUNK = 65_536L;

    private static final class FakeClock {
        long nowNanos;

        long current() {
            return nowNanos;
        }

        void advanceMillis(long millis) {
            nowNanos += millis * 1_000_000L;
        }
    }

    private static final class RecordingSender implements SceneAssetDownloadQueue.Sender {
        final List<SceneAssetChunkRequestC2S> sent = new ArrayList<>();
        boolean canSend = true;

        @Override
        public boolean canSend() {
            return canSend;
        }

        @Override
        public void send(SceneAssetChunkRequestC2S request) {
            sent.add(request);
        }
    }

    private static final class RecordingFailures implements SceneAssetDownloadQueue.FailureHandler {
        final List<String> reasons = new ArrayList<>();

        @Override
        public void onExhausted(AssetTransferRegistry.AssetEntry entry, String reason) {
            reasons.add(entry.sha256() + ":" + reason);
        }
    }

    private static final class Fixture {
        final FakeClock clock = new FakeClock();
        final RecordingSender sender = new RecordingSender();
        final RecordingFailures failures = new RecordingFailures();
        final AssetTransferRegistry registry = new AssetTransferRegistry();
        final SceneAssetDownloadQueue queue;

        Fixture(int windowChunks) {
            queue = new SceneAssetDownloadQueue(clock::current, sender, failures,
                    () -> 1000, () -> 3, () -> windowChunks, 100, 1000);
        }

        AssetTransferRegistry.AssetEntry entry(String sha256, long totalSize) {
            return registry.acquire(sha256, totalSize, false, null).entry();
        }

        void accept(AssetTransferRegistry.AssetEntry entry, long offset, long length) {
            registry.confirmAccepted(entry, offset + length);
            queue.onBytesReceived(entry, offset, length);
        }

    }

    private static List<Long> offsets(RecordingSender sender) {
        List<Long> result = new ArrayList<>();
        for (SceneAssetChunkRequestC2S request : sender.sent) {
            result.add(request.chunkOffset());
        }
        return result;
    }

    @Test
    void corruptResponsesCannotResetRetryBudgetForever() {
        Fixture f = new Fixture(1);
        var entry = f.entry(HASH_A, CHUNK);
        f.queue.enqueue(entry, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);
        for (int i = 0; i < 4; i++) {
            f.accept(entry, 0, CHUNK);
            f.registry.confirmAccepted(entry, 0); // writer rejects CRC
            assertEquals(i < 3, f.queue.onRetryableFailure(entry, "CRC"));
            f.clock.advanceMillis(1000);
            f.queue.tick();
        }
        assertEquals(1, f.failures.reasons.size());
        assertEquals(0, f.queue.pendingCount());
    }

    @Test
    void oldCompletionCannotRemoveReplacementTransfer() {
        Fixture f = new Fixture(1);
        var old = f.entry(HASH_A, CHUNK);
        f.queue.enqueue(old, SceneAssetDownloadQueue.Priority.PREFETCH);
        f.queue.cancel(HASH_A);
        f.registry.completeFailure(old);
        var replacement = f.entry(HASH_A, CHUNK);
        f.queue.enqueue(replacement, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);
        f.queue.onDownloadComplete(old);
        f.queue.onBusy(old, 250);
        f.queue.onBytesReceived(old, 0, CHUNK);
        assertEquals(1, f.queue.pendingCount());
        assertEquals(1, f.queue.inFlightCount());
        assertFalse(f.queue.onRetryableFailure(old, "late failure"));
    }

    @Test
    void verifiedProgressRestoresRetryAllowance() {
        Fixture f = new Fixture(1);
        var entry = f.entry(HASH_A, 2 * CHUNK);
        f.queue.enqueue(entry, SceneAssetDownloadQueue.Priority.PREFETCH);
        for (int i = 0; i < 3; i++) assertTrue(f.queue.onRetryableFailure(entry, "timeout"));
        f.registry.confirmBytes(entry, CHUNK);
        f.queue.onBytesCommitted(entry, CHUNK);
        assertTrue(f.queue.onRetryableFailure(entry, "timeout after progress"));
        assertTrue(f.failures.reasons.isEmpty());
    }

    @Test
    void oneTicketFillsTheWholeWindowWithContiguousOffsets() {
        Fixture f = new Fixture(4);
        f.queue.enqueue(f.entry(HASH_A, 8 * CHUNK), SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);

        assertEquals(List.of(0L, CHUNK, 2 * CHUNK, 3 * CHUNK), offsets(f.sender));
        assertEquals(4, f.queue.inFlightCount());
    }

    @Test
    void windowDoesNotGrowWhileNothingIsReceived() {
        Fixture f = new Fixture(4);
        f.queue.enqueue(f.entry(HASH_A, 8 * CHUNK), SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);

        for (int i = 0; i < 5; i++) {
            f.clock.advanceMillis(10);
            f.queue.tick();
        }
        assertEquals(4, f.sender.sent.size(), "没有回包时窗口不得继续膨胀");
    }

    /**
     * 报告 §3.3 的接缝回归：下一片只在「接收」时推进，与写盘确认无关。
     *
     * <p>这里刻意<b>不</b>调用 {@code registry.confirmBytes}——如果实现退回到「等落盘
     * 确认再发下一片」，这条断言会立刻失败。</p>
     */
    @Test
    void receivingAChunkRefillsTheWindowWithoutWaitingForDiskCommit() {
        Fixture f = new Fixture(4);
        AssetTransferRegistry.AssetEntry asset = f.entry(HASH_A, 8 * CHUNK);
        f.queue.enqueue(asset, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);

        f.accept(asset, 0L, CHUNK);

        assertEquals(0L, asset.confirmedBytes(), "本用例的前提就是写盘尚未确认");
        assertEquals(5, f.sender.sent.size());
        assertEquals(4 * CHUNK, f.sender.sent.get(4).chunkOffset());
    }

    @Test
    void inFlightNeverExceedsTheConfiguredWindow() {
        Fixture f = new Fixture(4);
        AssetTransferRegistry.AssetEntry asset = f.entry(HASH_A, 100 * CHUNK);
        f.queue.enqueue(asset, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);

        int peak = 0;
        for (long offset = 0; offset < 100 * CHUNK; offset += CHUNK) {
            f.accept(asset, offset, CHUNK);
            peak = Math.max(peak, f.queue.inFlightCount());
        }
        assertTrue(peak <= 4, "窗口上限被突破：" + peak);
    }

    @Test
    void finalShortChunkStopsExactlyAtTotalSize() {
        Fixture f = new Fixture(4);
        long totalSize = 3 * CHUNK + 100L;
        AssetTransferRegistry.AssetEntry asset = f.entry(HASH_A, totalSize);
        f.queue.enqueue(asset, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);

        assertEquals(List.of(0L, CHUNK, 2 * CHUNK, 3 * CHUNK), offsets(f.sender));
        assertEquals(100, f.sender.sent.get(3).chunkSize(), "末片必须是短尾，不能按 64 KiB 请求");
        f.accept(asset, 3 * CHUNK, 100L);

        assertEquals(4, f.sender.sent.size(), "越过 totalSize 不得再发出任何请求");
    }

    @Test
    void timeoutRewindsTheWholeWindowToTheAcceptedPrefix() {
        Fixture f = new Fixture(4);
        AssetTransferRegistry.AssetEntry asset = f.entry(HASH_A, 8 * CHUNK);
        f.queue.enqueue(asset, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);

        f.accept(asset, 0L, CHUNK);
        f.accept(asset, CHUNK, CHUNK);
        int before = f.sender.sent.size();
        long lastRequestId = f.sender.sent.get(before - 1).requestId();

        f.clock.advanceMillis(1500);
        f.queue.tick();
        f.clock.advanceMillis(150);
        f.queue.tick();

        assertEquals(before + 4, f.sender.sent.size(), "整窗回退后必须重新填满窗口");
        assertEquals(2 * CHUNK, f.sender.sent.get(before).chunkOffset(),
                "回退点必须是已接收前缀，而不是从头再来");
        assertTrue(f.sender.sent.get(before).requestId() > lastRequestId,
                "回退重发必须使用更大的 requestId，否则会被服务端判成陈旧请求");
        assertTrue(f.failures.reasons.isEmpty());
    }

    @Test
    void lateDuplicateAfterAResetStillReleasesItsWindowSlot() {
        Fixture f = new Fixture(2);
        AssetTransferRegistry.AssetEntry asset = f.entry(HASH_A, 8 * CHUNK);
        f.queue.enqueue(asset, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);

        // 上一窗的两片迟到到达：写盘流水线会判 DUPLICATE，但窗口槽位同样要归还。
        f.accept(asset, 0L, CHUNK);
        f.accept(asset, CHUNK, CHUNK);

        assertEquals(2, f.queue.inFlightCount());
        assertTrue(f.sender.sent.size() >= 4, "归还槽位后应继续补片");
    }

    @Test
    void busyRewindsTheWindowWithoutConsumingRetries() {
        Fixture f = new Fixture(4);
        AssetTransferRegistry.AssetEntry asset = f.entry(HASH_A, 8 * CHUNK);
        f.queue.enqueue(asset, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);
        assertEquals(4, f.queue.inFlightCount());

        f.queue.onBusy(asset, 50);
        assertEquals(0, f.queue.inFlightCount(), "BUSY 必须整窗回退，否则槽位永远占着");

        f.clock.advanceMillis(60);
        f.queue.tick();

        assertTrue(f.failures.reasons.isEmpty(), "BUSY 是正常背压，不是失败");
        assertEquals(4, f.queue.inFlightCount());
        assertEquals(0L, f.sender.sent.get(4).chunkOffset());
    }

    @Test
    void higherPriorityTicketTakesTheWindowSlotsFirst() {
        Fixture f = new Fixture(4);
        f.sender.canSend = false;
        f.queue.enqueue(f.entry(HASH_A, 8 * CHUNK), SceneAssetDownloadQueue.Priority.PREFETCH);
        f.queue.enqueue(f.entry(HASH_B, 8 * CHUNK), SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);

        f.sender.canSend = true;
        f.queue.tick();

        assertEquals(4, f.sender.sent.size());
        for (int i = 0; i < 4; i++) {
            assertEquals(HASH_B, f.sender.sent.get(i).sha256(),
                    "窗口槽位应被最高优先级的票先占满");
        }
    }

    @Test
    void resetAllDropsEveryOutstandingRequest() {
        Fixture f = new Fixture(4);
        f.queue.enqueue(f.entry(HASH_A, 8 * CHUNK), SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);
        assertEquals(4, f.queue.inFlightCount());

        f.queue.resetAll();
        assertEquals(0, f.queue.inFlightCount());
        assertEquals(0, f.queue.pendingCount());
        f.queue.tick();
        assertEquals(4, f.sender.sent.size(), "重置后不得再发出任何请求");
    }

    @Test
    void writePipelineBackpressureBoundsWindowAndResumesAfterDiskCommitsWithoutConsumingRetries(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) throws Exception {
        java.util.ArrayDeque<Runnable> writeTasks = new java.util.ArrayDeque<>();
        AssetTransferRegistry registry = new AssetTransferRegistry();
        ScenePartialStore partialStore = new ScenePartialStore(tempDir);
        java.util.List<String> exhausted = new java.util.ArrayList<>();
        java.util.List<com.habitrain.core.scene.network.SceneAssetChunkRequestC2S> sent = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean();

        final SceneAssetDownloadQueue[] queueRef = new SceneAssetDownloadQueue[1];
        SceneAssetWritePipeline pipeline = new SceneAssetWritePipeline(
                writeTasks::addLast,
                RandomAccessPartFile::new,
                partialStore,
                registry,
                new SceneAssetWritePipeline.Events() {
                    @Override
                    public void onCommitted(AssetTransferRegistry.AssetEntry entry, long committedBytes) {
                        if (queueRef[0].onBytesCommitted(entry, committedBytes)) {
                            queueRef[0].pump();
                        }
                    }

                    @Override
                    public void onComplete(AssetTransferRegistry.AssetEntry entry, java.nio.file.Path dataFile) {
                        completed.set(true);
                    }

                    @Override
                    public void onChunkRejected(AssetTransferRegistry.AssetEntry entry, String reason) {
                        fail("Unexpected chunk rejection: " + reason);
                    }
                },
                () -> 1_000L,
                2 // Small write queue cap (2) under window=4 to force backpressure!
        );

        SceneAssetDownloadQueue queue = new SceneAssetDownloadQueue(
                () -> 1_000_000L,
                new SceneAssetDownloadQueue.Sender() {
                    @Override public boolean canSend() { return true; }
                    @Override public void send(com.habitrain.core.scene.network.SceneAssetChunkRequestC2S r) { sent.add(r); }
                },
                (e, reason) -> exhausted.add(reason),
                () -> 5_000,
                () -> 1, // Very tight retry allowance: backpressure MUST NOT burn it!
                () -> 4,
                50,
                500
        );
        queueRef[0] = queue;
        queue.setWriteCapacity(pipeline::remainingWriteCapacity);

        int chunks = 6;
        byte[] payload = new byte[(int) (chunks * CHUNK)];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31);
        AssetTransferRegistry.AssetEntry entry = registry.acquire(HASH_A, payload.length, false, null).entry();
        registry.transition(entry, AssetTransferRegistry.State.DOWNLOADING);

        pipeline.begin(entry, partialStore.dataFile(HASH_A), 0L, "fp", null, () -> {}, reason -> fail(reason));
        while (!writeTasks.isEmpty()) writeTasks.pollFirst().run(); // openSlot

        queue.enqueue(entry, SceneAssetDownloadQueue.Priority.PRIMARY_RUNTIME);
        // Bounded by write capacity (2), even though network window is 4
        assertEquals(2, sent.size());
        assertEquals(2, queue.inFlightCount());

        // Deliver first 2 chunks while write thread is stalled (writeTasks NOT drained yet)
        for (int i = 0; i < 2; i++) {
            var req = sent.get(i);
            byte[] slice = java.util.Arrays.copyOfRange(payload, (int) req.chunkOffset(), (int) (req.chunkOffset() + req.chunkSize()));
            long crc = com.habitrain.core.api.scene.asset.SceneAssetCodec.calculateCrc32(slice, 0, slice.length);
            assertEquals(SceneAssetWritePipeline.Offer.ACCEPTED, pipeline.offer(entry, req.chunkOffset(), slice, crc));
            queue.onBytesReceived(entry, req.chunkOffset(), slice.length);
        }
        assertEquals(0, pipeline.remainingWriteCapacity(entry));
        assertEquals(2, sent.size(), "Refill must pause while write queue is saturated");

        // An extra chunk arriving under saturation returns BACKPRESSURE (not CONFLICT) and consumes 0 retries
        byte[] extraSlice = java.util.Arrays.copyOfRange(payload, (int) (2 * CHUNK), (int) (3 * CHUNK));
        long extraCrc = com.habitrain.core.api.scene.asset.SceneAssetCodec.calculateCrc32(extraSlice, 0, extraSlice.length);
        assertEquals(SceneAssetWritePipeline.Offer.BACKPRESSURE,
                pipeline.offer(entry, 2 * CHUNK, extraSlice, extraCrc));
        queue.onWriteBackpressure(entry, 2 * CHUNK);
        assertTrue(exhausted.isEmpty());

        // Drain stalled writes -> commits free write capacity and automatically resume remaining chunks!
        int deliveredIdx = 2;
        int guard = 0;
        while (!completed.get() && guard++ < 50) {
            while (!writeTasks.isEmpty()) {
                writeTasks.pollFirst().run();
            }
            while (deliveredIdx < sent.size()) {
                var req = sent.get(deliveredIdx++);
                byte[] slice = java.util.Arrays.copyOfRange(payload, (int) req.chunkOffset(), (int) (req.chunkOffset() + req.chunkSize()));
                long crc = com.habitrain.core.api.scene.asset.SceneAssetCodec.calculateCrc32(slice, 0, slice.length);
                SceneAssetWritePipeline.Offer offer = pipeline.offer(entry, req.chunkOffset(), slice, crc);
                if (offer == SceneAssetWritePipeline.Offer.ACCEPTED || offer == SceneAssetWritePipeline.Offer.DUPLICATE) {
                    queue.onBytesReceived(entry, req.chunkOffset(), slice.length);
                } else if (offer == SceneAssetWritePipeline.Offer.BACKPRESSURE) {
                    queue.onWriteBackpressure(entry, req.chunkOffset());
                } else {
                    fail("Unexpected offer: " + offer);
                }
            }
        }
        assertTrue(completed.get(), "Download must complete cleanly after disk stall resolves");
        assertTrue(exhausted.isEmpty(), "Backpressure must not exhaust retries");
    }
}

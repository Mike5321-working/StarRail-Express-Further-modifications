package com.habitrain.core.scene.client.replay;

import org.jetbrains.annotations.Nullable;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * External FFmpeg H.264 (+ optional AAC-LC stereo audio) / MP4 writer.
 *
 * <p>Streams OpenGL's bottom-up {@code bgr24} frames directly into FFmpeg's {@code stdin} with SIMD
 * vertical flip and BT.709 color-space conversion, while passing pre-mixed 48 kHz 16-bit stereo PCM
 * via a temporary file to prevent dual-pipe deadlocks and maintain exact A/V sync.</p>
 */
final class ReplayMp4Writer implements ReplayVideoWriter {
    static final class FfmpegTimeoutException extends IOException {
        FfmpegTimeoutException(String message) { super(message); }
        FfmpegTimeoutException(String message, Throwable cause) { super(message, cause); }
    }

    static final class FfmpegProcessException extends IOException {
        FfmpegProcessException(String message) { super(message); }
        FfmpegProcessException(String message, Throwable cause) { super(message, cause); }
    }

    private static final int AUDIO_SAMPLE_RATE = 48_000;
    private static final int AUDIO_CHANNELS = 2;
    private static final int MAX_LOG_BYTES = 16 * 1024;
    private static final long MIN_FINISH_TIMEOUT_SECONDS = 120L;
    private static final long MAX_FINISH_TIMEOUT_SECONDS = 600L;
    private static final long DEFAULT_WRITE_STALL_TIMEOUT_MS = 30_000L;

    private final Process process;
    private final OutputStream rawVideoOut;
    private final OutputStream videoOut;
    private final Thread logDrainThread;
    private final Thread stallWatchdog;
    private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream(1024);
    private final @Nullable Path tempAudioPcm;
    private final boolean deleteAudioOnClose;
    private final int expectedBytes;
    private final int width;
    private final long writeStallTimeoutNs;
    private final long finishTimeoutOverrideMs;
    private int writtenFrames;
    private volatile boolean aborted;
    private volatile boolean finished;
    private volatile boolean closed;
    private final java.util.concurrent.atomic.AtomicBoolean writeInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicLong writeStartNs = new java.util.concurrent.atomic.AtomicLong(0L);
    private final java.util.concurrent.atomic.AtomicBoolean writeTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean finishInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicLong finishDeadlineNs = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
    private final java.util.concurrent.atomic.AtomicBoolean finishTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);

    ReplayMp4Writer(Path ffmpegExecutable, Path path, int width, int height, int fps) throws IOException {
        this(ffmpegExecutable, path, width, height, fps, (short[]) null, ReplayExportQuality.DEFAULT);
    }

    ReplayMp4Writer(Path ffmpegExecutable, Path path, int width, int height, int fps,
                    @Nullable short[] soundtrackStereo48k) throws IOException {
        this(ffmpegExecutable, path, width, height, fps, soundtrackStereo48k, ReplayExportQuality.DEFAULT);
    }

    ReplayMp4Writer(Path ffmpegExecutable, Path path, int width, int height, int fps,
                    @Nullable short[] soundtrackStereo48k, ReplayExportQuality quality) throws IOException {
        this(ffmpegExecutable, path, width, height, fps,
                writeTempPcmIfPresent(path, soundtrackStereo48k), quality, true);
    }

    /** Streaming constructor accepting a pre-mixed 48 kHz s16le stereo PCM file on disk (zero giant heap array). */
    ReplayMp4Writer(Path ffmpegExecutable, Path path, int width, int height, int fps,
                    @Nullable Path preMixedAudioPcmFile, ReplayExportQuality quality,
                    boolean deleteAudioOnClose) throws IOException {
        this(ffmpegExecutable, path, width, height, fps, preMixedAudioPcmFile, quality, deleteAudioOnClose, false);
    }

    /** Streaming constructor supporting both 3-byte {@code bgr24} and GPU-native 4-byte {@code bgra} frames. */
    ReplayMp4Writer(Path ffmpegExecutable, Path path, int width, int height, int fps,
                    @Nullable Path preMixedAudioPcmFile, ReplayExportQuality quality,
                    boolean deleteAudioOnClose, boolean bgra) throws IOException {
        Objects.requireNonNull(ffmpegExecutable, "ffmpegExecutable");
        Objects.requireNonNull(path, "path");
        ReplayExportQuality effectiveQuality = quality == null ? ReplayExportQuality.DEFAULT : quality;
        if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
            throw new IllegalArgumentException("MP4 dimensions must be positive even integers: " + width + "x" + height);
        }
        if (fps <= 0) {
            throw new IllegalArgumentException("FPS must be positive: " + fps);
        }
        this.expectedBytes = Math.multiplyExact(Math.multiplyExact(width, height), bgra ? 4 : 3);
        this.width = width;

        Path parent = path.toAbsolutePath().normalize().getParent();
        if (parent != null) Files.createDirectories(parent);

        Path audioTemp = preMixedAudioPcmFile != null && Files.exists(preMixedAudioPcmFile)
                && Files.size(preMixedAudioPcmFile) >= AUDIO_CHANNELS * 2L ? preMixedAudioPcmFile : null;
        Process started = null;
        try {
            List<String> cmd = buildCommand(ffmpegExecutable, path, width, height, fps, audioTemp, effectiveQuality, bgra);
            started = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start();
            this.tempAudioPcm = preMixedAudioPcmFile;
            this.deleteAudioOnClose = deleteAudioOnClose;
            this.process = started;
            this.rawVideoOut = started.getOutputStream();
            this.videoOut = new BufferedOutputStream(this.rawVideoOut, 256 * 1024);
            this.writeStallTimeoutNs = TimeUnit.MILLISECONDS.toNanos(DEFAULT_WRITE_STALL_TIMEOUT_MS);
            this.finishTimeoutOverrideMs = -1L;
            this.logDrainThread = Thread.ofPlatform().daemon().name("habitrain-ffmpeg-log").start(this::drainOutput);
            this.stallWatchdog = startStallWatchdog();
        } catch (IOException | RuntimeException | Error failure) {
            if (started != null) {
                started.destroyForcibly();
                awaitProcessExitUninterruptibly(started, 1_000L);
            }
            if (deleteAudioOnClose) deleteQuietly(preMixedAudioPcmFile);
            throw failure;
        }
    }

    /** Test constructor accepting a controllable {@link Process} stub and short stall/finish timeouts. */
    ReplayMp4Writer(Process process, int width, int height,
                    @Nullable Path tempAudioPcm, boolean deleteAudioOnClose, boolean bgra,
                    long writeStallTimeoutMs, long finishTimeoutMs) {
        this.process = Objects.requireNonNull(process, "process");
        this.width = width;
        this.expectedBytes = Math.multiplyExact(Math.multiplyExact(width, height), bgra ? 4 : 3);
        this.tempAudioPcm = tempAudioPcm;
        this.deleteAudioOnClose = deleteAudioOnClose;
        this.rawVideoOut = process.getOutputStream();
        this.videoOut = new BufferedOutputStream(this.rawVideoOut, 256 * 1024);
        this.writeStallTimeoutNs = TimeUnit.MILLISECONDS.toNanos(Math.max(50L, writeStallTimeoutMs));
        this.finishTimeoutOverrideMs = Math.max(50L, finishTimeoutMs);
        this.logDrainThread = Thread.ofPlatform().daemon().name("habitrain-ffmpeg-log").start(this::drainOutput);
        this.stallWatchdog = startStallWatchdog();
    }

    private Thread startStallWatchdog() {
        return Thread.ofPlatform().daemon().name("habitrain-ffmpeg-watchdog").start(() -> {
            long pollMs = Math.clamp(TimeUnit.NANOSECONDS.toMillis(writeStallTimeoutNs) / 4L, 20L, 250L);
            while (!closed && !aborted) {
                long now = System.nanoTime();
                if (writeInProgress.get() && now - writeStartNs.get() >= writeStallTimeoutNs) {
                    if (writeTimedOut.compareAndSet(false, true)) {
                        forceBreakPipeAsync();
                    }
                    return;
                }
                if (finishInProgress.get() && now >= finishDeadlineNs.get()) {
                    if (finishTimedOut.compareAndSet(false, true)) {
                        forceBreakPipeAsync();
                    }
                    return;
                }
                try {
                    Thread.sleep(pollMs);
                } catch (InterruptedException ignored) {
                    if (closed || aborted) return;
                }
            }
        });
    }

    private void forceBreakPipeAsync() {
        try {
            process.destroyForcibly();
        } catch (Throwable ignored) {}
        Thread.ofPlatform().daemon().name("habitrain-ffmpeg-abort").start(() -> {
            try {
                rawVideoOut.close();
            } catch (Throwable ignored) {}
            awaitProcessExitUninterruptibly(process, 3_000L);
            joinUninterruptibly(logDrainThread, 1_000L);
        });
    }

    private static @Nullable Path writeTempPcmIfPresent(Path outputPath, @Nullable short[] soundtrackStereo48k) throws IOException {
        if (soundtrackStereo48k == null || soundtrackStereo48k.length < AUDIO_CHANNELS) return null;
        Path parent = outputPath.toAbsolutePath().normalize().getParent();
        if (parent != null) Files.createDirectories(parent);
        return writeTempPcm(parent != null ? parent : Path.of("."), soundtrackStereo48k);
    }

    static List<String> buildCommand(Path ffmpegExecutable, Path outputPath, int width, int height, int fps,
                                     @Nullable Path audioPcmFile) {
        return buildCommand(ffmpegExecutable, outputPath, width, height, fps, audioPcmFile, ReplayExportQuality.DEFAULT);
    }

    static List<String> buildCommand(Path ffmpegExecutable, Path outputPath, int width, int height, int fps,
                                     @Nullable Path audioPcmFile, ReplayExportQuality quality) {
        return buildCommand(ffmpegExecutable, outputPath, width, height, fps, audioPcmFile, quality, false);
    }

    static List<String> buildCommand(Path ffmpegExecutable, Path outputPath, int width, int height, int fps,
                                     @Nullable Path audioPcmFile, ReplayExportQuality quality, boolean bgra) {
        ReplayExportQuality q = quality == null ? ReplayExportQuality.DEFAULT : quality;
        List<String> cmd = new ArrayList<>(44);
        cmd.add(ffmpegExecutable.toAbsolutePath().toString());
        cmd.add("-y");
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-f");
        cmd.add("rawvideo");
        cmd.add("-pix_fmt");
        cmd.add(bgra ? "bgra" : "bgr24");
        cmd.add("-s");
        cmd.add(width + "x" + height);
        cmd.add("-r");
        cmd.add(Integer.toString(fps));
        cmd.add("-i");
        cmd.add("pipe:0");
        if (audioPcmFile != null) {
            cmd.add("-f");
            cmd.add("s16le");
            cmd.add("-ar");
            cmd.add(Integer.toString(AUDIO_SAMPLE_RATE));
            cmd.add("-ac");
            cmd.add(Integer.toString(AUDIO_CHANNELS));
            cmd.add("-i");
            cmd.add(audioPcmFile.toAbsolutePath().toString());
        }
        cmd.add("-vf");
        cmd.add("vflip,scale=in_range=full:out_color_matrix=bt709:out_range=tv");
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add(width >= 2560 ? "fast" : "medium");
        cmd.add("-crf");
        cmd.add(Integer.toString(q.crf));
        if (q.darkSceneAq) {
            cmd.add("-aq-mode");
            cmd.add("3");
            cmd.add("-aq-strength");
            cmd.add("0.85");
        }
        int maxrateKbps = q.maxrateKbps(width, height);
        if (maxrateKbps > 0) {
            cmd.add("-maxrate");
            cmd.add(maxrateKbps + "k");
            cmd.add("-bufsize");
            cmd.add(q.bufsizeKbps(width, height) + "k");
        }
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        cmd.add("-colorspace");
        cmd.add("bt709");
        cmd.add("-color_primaries");
        cmd.add("bt709");
        cmd.add("-color_trc");
        cmd.add("bt709");
        cmd.add("-color_range");
        cmd.add("tv");
        if (audioPcmFile != null) {
            cmd.add("-c:a");
            cmd.add("aac");
            cmd.add("-b:a");
            cmd.add(q.audioBitrateKbps + "k");
            cmd.add("-shortest");
        }
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add("-f");
        cmd.add("mp4");
        cmd.add(outputPath.toAbsolutePath().toString());
        return cmd;
    }

    private static Path writeTempPcm(Path directory, short[] interleavedStereo48k) throws IOException {
        Path temp = Files.createTempFile(directory, ".replay-audio-", ".pcm");
        int sampleCount = interleavedStereo48k.length & ~1;
        byte[] chunk = new byte[65536];
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temp), 65536)) {
            int offset = 0;
            while (offset < sampleCount) {
                int batchSamples = Math.min(chunk.length / 2, sampleCount - offset);
                for (int i = 0; i < batchSamples; i++) {
                    short s = interleavedStereo48k[offset + i];
                    chunk[i * 2] = (byte) (s & 0xFF);
                    chunk[i * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
                }
                out.write(chunk, 0, batchSamples * 2);
                offset += batchSamples;
            }
        } catch (IOException | RuntimeException | Error failure) {
            deleteQuietly(temp);
            throw failure;
        }
        return temp;
    }

    private void drainOutput() {
        byte[] buf = new byte[4096];
        try (InputStream in = process.getInputStream()) {
            int n;
            while ((n = in.read(buf)) != -1) {
                synchronized (logBuffer) {
                    int remaining = MAX_LOG_BYTES - logBuffer.size();
                    if (remaining > 0) {
                        logBuffer.write(buf, 0, Math.min(n, remaining));
                    }
                }
            }
        } catch (IOException ignored) {}
    }

    private String capturedLog() {
        synchronized (logBuffer) {
            return logBuffer.toString(StandardCharsets.UTF_8).trim();
        }
    }

    static long finishTimeoutSeconds(int frames, int width) {
        long dynamic = MIN_FINISH_TIMEOUT_SECONDS + Math.max(0, frames) / 60L + (width >= 2560 ? 60L : 0L);
        return Math.clamp(dynamic, MIN_FINISH_TIMEOUT_SECONDS, MAX_FINISH_TIMEOUT_SECONDS);
    }

    @Override
    public void add(byte[] bottomUpBgr) throws IOException {
        if (bottomUpBgr.length != expectedBytes) {
            throw new IOException("Unexpected video frame size: " + bottomUpBgr.length + " != " + expectedBytes);
        }
        if (aborted) {
            throw new IOException("FFmpeg export aborted");
        }
        writeStartNs.set(System.nanoTime());
        writeInProgress.set(true);
        try {
            videoOut.write(bottomUpBgr);
            writtenFrames++;
        } catch (IOException writeFailure) {
            if (writeTimedOut.get()) {
                throw new FfmpegTimeoutException("Timed out waiting for FFmpeg to read video frame", writeFailure);
            }
            if (aborted) {
                throw new IOException("FFmpeg export aborted", writeFailure);
            }
            waitBrieflyForLog();
            String details = capturedLog();
            if (!details.isEmpty()) {
                throw new FfmpegProcessException("FFmpeg pipe failed: " + details, writeFailure);
            }
            if (!process.isAlive()) {
                throw new FfmpegProcessException("FFmpeg exited early with code " + process.exitValue(), writeFailure);
            }
            throw writeFailure;
        } finally {
            writeInProgress.set(false);
        }
    }

    @Override
    public void finish() throws IOException {
        if (finished) return;
        finished = true;
        if (aborted) {
            throw new IOException("FFmpeg export aborted");
        }
        long timeoutMs = finishTimeoutOverrideMs > 0L
                ? finishTimeoutOverrideMs
                : TimeUnit.SECONDS.toMillis(finishTimeoutSeconds(writtenFrames, width));
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        finishDeadlineNs.set(deadlineNs);
        finishInProgress.set(true);
        try {
            try {
                videoOut.flush();
                videoOut.close();
            } catch (IOException closeFailure) {
                if (finishTimedOut.get()) {
                    throw new FfmpegTimeoutException("Timed out after " + timeoutMs + "ms flushing FFmpeg input", closeFailure);
                }
                if (aborted) {
                    throw new IOException("FFmpeg export aborted", closeFailure);
                }
                waitBrieflyForLog();
                String details = capturedLog();
                if (!details.isEmpty()) {
                    throw new FfmpegProcessException("FFmpeg input close failed: " + details, closeFailure);
                }
                throw closeFailure;
            }
            int exitCode;
            try {
                boolean exited = false;
                while (!aborted) {
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                    if (remainingMs <= 0L) break;
                    if (process.waitFor(Math.min(1000L, remainingMs), TimeUnit.MILLISECONDS)) {
                        exited = true;
                        break;
                    }
                }
                if (aborted) {
                    throw new IOException("FFmpeg export aborted");
                }
                if (!exited) {
                    finishTimedOut.set(true);
                    process.destroyForcibly();
                    process.waitFor(3, TimeUnit.SECONDS);
                    throw new FfmpegTimeoutException("Timed out after " + timeoutMs + "ms waiting for FFmpeg to finalize MP4");
                }
                exitCode = process.exitValue();
                logDrainThread.join(3000);
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for FFmpeg to finalize MP4", interrupted);
            }
            if (exitCode != 0) {
                String details = capturedLog();
                throw new FfmpegProcessException("FFmpeg exited with code " + exitCode
                        + (details.isEmpty() ? "" : ": " + details));
            }
        } finally {
            finishInProgress.set(false);
        }
    }

    @Override
    public void abort() {
        if (aborted) return;
        aborted = true;
        stallWatchdog.interrupt();
        // Destroy subprocess FIRST and hand pipe close + process reap to a daemon thread
        // so cancelling from the client UI thread never blocks on a full stdin pipe or flush().
        forceBreakPipeAsync();
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        stallWatchdog.interrupt();
        boolean wasInterrupted = Thread.interrupted();
        try {
            if (aborted || !finished) {
                // Kill subprocess before closing raw stdin (skipping BufferedOutputStream.flush)
                // so abnormal/cancelled teardown cannot block on a stalled FFmpeg pipe.
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
                try {
                    rawVideoOut.close();
                } catch (IOException ignored) {}
            } else {
                try {
                    rawVideoOut.close();
                } catch (IOException ignored) {}
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
            awaitProcessExitUninterruptibly(process, 3_000L);
            joinUninterruptibly(logDrainThread, 1_000L);
        } finally {
            try {
                if (deleteAudioOnClose) deleteQuietly(tempAudioPcm);
            } finally {
                if (wasInterrupted) Thread.currentThread().interrupt();
            }
        }
    }

    static boolean awaitProcessExitUninterruptibly(@Nullable Process process, long timeoutMs) {
        if (process == null) return true;
        boolean wasInterrupted = Thread.interrupted();
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        try {
            while (process.isAlive()) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) return !process.isAlive();
                try {
                    if (process.waitFor(remainingNs, TimeUnit.NANOSECONDS)) return true;
                } catch (InterruptedException interrupted) {
                    wasInterrupted = true;
                }
            }
            return true;
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt();
        }
    }

    private static void joinUninterruptibly(@Nullable Thread thread, long timeoutMs) {
        if (thread == null) return;
        boolean wasInterrupted = Thread.interrupted();
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        try {
            while (thread.isAlive()) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                if (remainingMs <= 0L) return;
                try {
                    thread.join(remainingMs);
                } catch (InterruptedException interrupted) {
                    wasInterrupted = true;
                }
            }
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt();
        }
    }

    private void waitBrieflyForLog() {
        awaitProcessExitUninterruptibly(process, 1_000L);
        joinUninterruptibly(logDrainThread, 500L);
    }

    private static void deleteQuietly(@Nullable Path path) {
        if (path == null) return;
        try {
            ReplayVideoExport.deleteFileWithRetry(path);
        } catch (IOException ignored) {}
    }
}

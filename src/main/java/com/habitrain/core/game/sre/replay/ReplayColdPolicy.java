package com.habitrain.core.game.sre.replay;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Locale;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/**
 * Per-world cold replay tier & remote archive transfer policy, persisted atomically at
 * {@code <world>/habitrain/replay-archive/cold-policy.json}.
 *
 * <p>Never stores plaintext transfer passwords — only salted SCRAM-SHA-256 verifiers.</p>
 */
public record ReplayColdPolicy(
        long coldLimitBytes,
        boolean transferEnabled,
        boolean multiplexMinecraftPort,
        int standalonePort,
        boolean scheduleEnabled,
        int windowStartMinute,
        int windowEndMinute,
        String zoneId,
        int maxOnlinePlayers,
        boolean pauseDuringActiveMatch,
        boolean abortOnPlayerJoin,
        int compressionLevel,
        int maxBatchMiB,
        int bandwidthLimitMiBps,
        boolean autoDeleteAfterTransfer,
        String passwordSaltBase64,
        int passwordIterations,
        String storedKeyBase64,
        String serverKeyBase64
) {
    public static final long MIB = 1L << 20;
    public static final long GIB = 1L << 30;
    public static final long DEFAULT_COLD_LIMIT = 30L * GIB;
    public static final long MAX_COLD_LIMIT = 4096L * GIB;

    public static final int DEFAULT_STANDALONE_PORT = 35401;
    public static final int MIN_PORT = 1024;
    public static final int MAX_PORT = 65535;

    public static final int DEFAULT_WINDOW_START_MINUTE = 3 * 60; // 03:00
    public static final int DEFAULT_WINDOW_END_MINUTE = 6 * 60;   // 06:00

    public static final int DEFAULT_COMPRESSION_LEVEL = 6;
    public static final int DEFAULT_MAX_BATCH_MIB = 512;
    public static final int MIN_BATCH_MIB = 64;
    public static final int MAX_BATCH_MIB = 4096;

    public static final int DEFAULT_BANDWIDTH_MIBPS = 20;
    public static final int MAX_BANDWIDTH_MIBPS = 1000;

    public static final int MAX_ONLINE_PLAYERS_CAP = 999;
    public static final int MAX_PASSWORD_LENGTH = 128;

    private static final String FILE_NAME = "cold-policy.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static ReplayColdPolicy defaults() {
        return new ReplayColdPolicy(
                DEFAULT_COLD_LIMIT,
                false,
                true,
                DEFAULT_STANDALONE_PORT,
                true,
                DEFAULT_WINDOW_START_MINUTE,
                DEFAULT_WINDOW_END_MINUTE,
                "",
                0,
                true,
                true,
                DEFAULT_COMPRESSION_LEVEL,
                DEFAULT_MAX_BATCH_MIB,
                DEFAULT_BANDWIDTH_MIBPS,
                true,
                "",
                ReplayScramAuth.DEFAULT_ITERATIONS,
                "",
                ""
        );
    }

    public static boolean validColdLimit(long value) {
        return value == 0L || (value >= MIB && value <= MAX_COLD_LIMIT);
    }

    public static int normalizeCompressionLevel(int level) {
        if (level <= 0) return 0;
        if (level <= 3) return 1;
        if (level <= 7) return 6;
        return 9;
    }

    public static boolean isValidZoneId(String zone) {
        if (zone == null || zone.isBlank()) return true;
        try {
            ZoneId.of(zone.trim());
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static String normalizeZoneId(String zone) {
        if (zone == null) return "";
        String trimmed = zone.trim();
        if (trimmed.isEmpty()) return "";
        try {
            return ZoneId.of(trimmed).getId();
        } catch (Exception ignored) {
            return "";
        }
    }

    public static int parseMinuteOfDay(String hhmm) {
        if (hhmm == null) return -1;
        String s = hhmm.trim();
        int colon = s.indexOf(':');
        if (colon <= 0 || colon >= s.length() - 1) return -1;
        try {
            int h = Integer.parseInt(s.substring(0, colon));
            int m = Integer.parseInt(s.substring(colon + 1));
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    public static String formatMinuteOfDay(int minute) {
        int clamped = Math.floorMod(minute, 1440);
        return String.format(Locale.ROOT, "%02d:%02d", clamped / 60, clamped % 60);
    }

    public ReplayColdPolicy sanitized() {
        long clampedCold = validColdLimit(coldLimitBytes) ? coldLimitBytes : DEFAULT_COLD_LIMIT;
        int clampedPort = (standalonePort >= MIN_PORT && standalonePort <= MAX_PORT) ? standalonePort : DEFAULT_STANDALONE_PORT;
        int clampedStart = (windowStartMinute >= 0 && windowStartMinute < 1440) ? windowStartMinute : DEFAULT_WINDOW_START_MINUTE;
        int clampedEnd = (windowEndMinute >= 0 && windowEndMinute < 1440) ? windowEndMinute : DEFAULT_WINDOW_END_MINUTE;
        String normZone = normalizeZoneId(zoneId);
        int clampedOnline = Math.max(0, Math.min(MAX_ONLINE_PLAYERS_CAP, maxOnlinePlayers));
        int clampedComp = normalizeCompressionLevel(compressionLevel);
        int clampedBatch = Math.max(MIN_BATCH_MIB, Math.min(MAX_BATCH_MIB, maxBatchMiB));
        int clampedBw = Math.max(0, Math.min(MAX_BANDWIDTH_MIBPS, bandwidthLimitMiBps));

        ReplayScramAuth.Verifier v = verifierOrNull();
        String salt = v != null ? v.saltBase64() : "";
        int iters = v != null ? v.iterations() : ReplayScramAuth.DEFAULT_ITERATIONS;
        String stored = v != null ? v.storedKeyBase64() : "";
        String server = v != null ? v.serverKeyBase64() : "";

        return new ReplayColdPolicy(
                clampedCold,
                transferEnabled,
                multiplexMinecraftPort,
                clampedPort,
                scheduleEnabled,
                clampedStart,
                clampedEnd,
                normZone,
                clampedOnline,
                pauseDuringActiveMatch,
                abortOnPlayerJoin,
                clampedComp,
                clampedBatch,
                clampedBw,
                autoDeleteAfterTransfer,
                salt,
                iters,
                stored,
                server
        );
    }

    public ReplayScramAuth.Verifier verifierOrNull() {
        ReplayScramAuth.Verifier v = new ReplayScramAuth.Verifier(
                passwordSaltBase64 == null ? "" : passwordSaltBase64,
                passwordIterations,
                storedKeyBase64 == null ? "" : storedKeyBase64,
                serverKeyBase64 == null ? "" : serverKeyBase64
        );
        return v.isValid() ? v : null;
    }

    public boolean hasPassword() {
        return verifierOrNull() != null;
    }

    public ZoneId resolvedZone() {
        if (zoneId != null && !zoneId.isBlank()) {
            try {
                return ZoneId.of(zoneId.trim());
            } catch (Exception ignored) {}
        }
        return ZoneId.systemDefault();
    }

    /**
     * Checks whether {@code now} lies within the configured daily transfer window.
     * Supports overnight ranges (e.g. 23:00 -> 05:00) and equal start/end (always open).
     */
    public boolean isWithinScheduleWindow(Instant now) {
        if (!scheduleEnabled) return true;
        if (windowStartMinute == windowEndMinute) return true;
        ZonedDateTime zdt = ZonedDateTime.ofInstant(now, resolvedZone());
        LocalTime local = zdt.toLocalTime();
        int currentMinute = local.getHour() * 60 + local.getMinute();
        if (windowStartMinute < windowEndMinute) {
            return currentMinute >= windowStartMinute && currentMinute < windowEndMinute;
        }
        // Overnight window (e.g. 23:00 .. 05:00)
        return currentMinute >= windowStartMinute || currentMinute < windowEndMinute;
    }

    public long maxBatchBytes() {
        return (long) maxBatchMiB * MIB;
    }

    public long bandwidthLimitBytesPerSecond() {
        return bandwidthLimitMiBps <= 0 ? 0L : (long) bandwidthLimitMiBps * MIB;
    }

    public ReplayColdPolicy withColdLimit(long newColdLimit) {
        if (!validColdLimit(newColdLimit)) {
            throw new IllegalArgumentException("Invalid cold replay limit: " + newColdLimit);
        }
        return new ReplayColdPolicy(
                newColdLimit, transferEnabled, multiplexMinecraftPort, standalonePort,
                scheduleEnabled, windowStartMinute, windowEndMinute, zoneId,
                maxOnlinePlayers, pauseDuringActiveMatch, abortOnPlayerJoin,
                compressionLevel, maxBatchMiB, bandwidthLimitMiBps, autoDeleteAfterTransfer,
                passwordSaltBase64, passwordIterations, storedKeyBase64, serverKeyBase64
        );
    }

    public ReplayColdPolicy withTransferEnabled(boolean enabled) {
        return new ReplayColdPolicy(
                coldLimitBytes, enabled, multiplexMinecraftPort, standalonePort,
                scheduleEnabled, windowStartMinute, windowEndMinute, zoneId,
                maxOnlinePlayers, pauseDuringActiveMatch, abortOnPlayerJoin,
                compressionLevel, maxBatchMiB, bandwidthLimitMiBps, autoDeleteAfterTransfer,
                passwordSaltBase64, passwordIterations, storedKeyBase64, serverKeyBase64
        );
    }

    public ReplayColdPolicy withNewPassword(String password) {
        ReplayScramAuth.Verifier v = ReplayScramAuth.createVerifier(password);
        return new ReplayColdPolicy(
                coldLimitBytes, transferEnabled, multiplexMinecraftPort, standalonePort,
                scheduleEnabled, windowStartMinute, windowEndMinute, zoneId,
                maxOnlinePlayers, pauseDuringActiveMatch, abortOnPlayerJoin,
                compressionLevel, maxBatchMiB, bandwidthLimitMiBps, autoDeleteAfterTransfer,
                v.saltBase64(), v.iterations(), v.storedKeyBase64(), v.serverKeyBase64()
        );
    }

    public ReplayColdPolicy withoutPassword() {
        return new ReplayColdPolicy(
                coldLimitBytes, transferEnabled, multiplexMinecraftPort, standalonePort,
                scheduleEnabled, windowStartMinute, windowEndMinute, zoneId,
                maxOnlinePlayers, pauseDuringActiveMatch, abortOnPlayerJoin,
                compressionLevel, maxBatchMiB, bandwidthLimitMiBps, autoDeleteAfterTransfer,
                "", ReplayScramAuth.DEFAULT_ITERATIONS, "", ""
        );
    }

    public static Path policyPath(Path archiveRoot) {
        return archiveRoot.resolve(FILE_NAME);
    }

    public static ReplayColdPolicy load(Path archiveRoot) {
        Path file = policyPath(archiveRoot);
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            return defaults();
        }
        try {
            if (Files.size(file) > 64 * 1024) {
                LoggerFactory.getLogger(ReplayColdPolicy.class).warn("Ignoring oversized cold-policy.json at {}", file);
                return defaults();
            }
            String json = Files.readString(file, StandardCharsets.UTF_8);
            DiskForm parsed = GSON.fromJson(json, DiskForm.class);
            if (parsed == null) return defaults();
            return parsed.toPolicy().sanitized();
        } catch (IOException | RuntimeException e) {
            LoggerFactory.getLogger(ReplayColdPolicy.class).warn("Could not parse {}, using defaults", file, e);
            return defaults();
        }
    }

    public static void save(Path archiveRoot, ReplayColdPolicy policy) throws IOException {
        ReplayColdPolicy clean = policy.sanitized();
        Files.createDirectories(archiveRoot);
        Path target = policyPath(archiveRoot);
        Path tmp = target.resolveSibling(FILE_NAME + ".part");
        String json = GSON.toJson(DiskForm.from(clean));
        Files.deleteIfExists(tmp);
        try {
            Files.writeString(tmp, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            try {
                Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp, target, REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** JSON-friendly mutable bean with defaults for missing fields on upgrade. */
    private static final class DiskForm {
        Long coldLimitBytes;
        Boolean transferEnabled;
        Boolean multiplexMinecraftPort;
        Integer standalonePort;
        Boolean scheduleEnabled;
        Integer windowStartMinute;
        Integer windowEndMinute;
        String zoneId;
        Integer maxOnlinePlayers;
        Boolean pauseDuringActiveMatch;
        Boolean abortOnPlayerJoin;
        Integer compressionLevel;
        Integer maxBatchMiB;
        Integer bandwidthLimitMiBps;
        Boolean autoDeleteAfterTransfer;
        String passwordSaltBase64;
        Integer passwordIterations;
        String storedKeyBase64;
        String serverKeyBase64;

        static DiskForm from(ReplayColdPolicy p) {
            DiskForm d = new DiskForm();
            d.coldLimitBytes = p.coldLimitBytes();
            d.transferEnabled = p.transferEnabled();
            d.multiplexMinecraftPort = p.multiplexMinecraftPort();
            d.standalonePort = p.standalonePort();
            d.scheduleEnabled = p.scheduleEnabled();
            d.windowStartMinute = p.windowStartMinute();
            d.windowEndMinute = p.windowEndMinute();
            d.zoneId = p.zoneId();
            d.maxOnlinePlayers = p.maxOnlinePlayers();
            d.pauseDuringActiveMatch = p.pauseDuringActiveMatch();
            d.abortOnPlayerJoin = p.abortOnPlayerJoin();
            d.compressionLevel = p.compressionLevel();
            d.maxBatchMiB = p.maxBatchMiB();
            d.bandwidthLimitMiBps = p.bandwidthLimitMiBps();
            d.autoDeleteAfterTransfer = p.autoDeleteAfterTransfer();
            d.passwordSaltBase64 = p.passwordSaltBase64();
            d.passwordIterations = p.passwordIterations();
            d.storedKeyBase64 = p.storedKeyBase64();
            d.serverKeyBase64 = p.serverKeyBase64();
            return d;
        }

        ReplayColdPolicy toPolicy() {
            ReplayColdPolicy def = defaults();
            return new ReplayColdPolicy(
                    coldLimitBytes != null ? coldLimitBytes : def.coldLimitBytes(),
                    transferEnabled != null ? transferEnabled : def.transferEnabled(),
                    multiplexMinecraftPort != null ? multiplexMinecraftPort : def.multiplexMinecraftPort(),
                    standalonePort != null ? standalonePort : def.standalonePort(),
                    scheduleEnabled != null ? scheduleEnabled : def.scheduleEnabled(),
                    windowStartMinute != null ? windowStartMinute : def.windowStartMinute(),
                    windowEndMinute != null ? windowEndMinute : def.windowEndMinute(),
                    zoneId != null ? zoneId : def.zoneId(),
                    maxOnlinePlayers != null ? maxOnlinePlayers : def.maxOnlinePlayers(),
                    pauseDuringActiveMatch != null ? pauseDuringActiveMatch : def.pauseDuringActiveMatch(),
                    abortOnPlayerJoin != null ? abortOnPlayerJoin : def.abortOnPlayerJoin(),
                    compressionLevel != null ? compressionLevel : def.compressionLevel(),
                    maxBatchMiB != null ? maxBatchMiB : def.maxBatchMiB(),
                    bandwidthLimitMiBps != null ? bandwidthLimitMiBps : def.bandwidthLimitMiBps(),
                    autoDeleteAfterTransfer != null ? autoDeleteAfterTransfer : def.autoDeleteAfterTransfer(),
                    passwordSaltBase64 != null ? passwordSaltBase64 : "",
                    passwordIterations != null ? passwordIterations : ReplayScramAuth.DEFAULT_ITERATIONS,
                    storedKeyBase64 != null ? storedKeyBase64 : "",
                    serverKeyBase64 != null ? serverKeyBase64 : ""
            );
        }
    }
}

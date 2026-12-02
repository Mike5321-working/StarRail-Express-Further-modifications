package com.habitrain.core.game.sre.replay;

import com.habitrain.core.api.match.replay.ReplayMapManifest;
import com.habitrain.core.network.replay.ReplayArchiveData;
import com.habitrain.core.network.replay.ReplayPackets;
import com.habitrain.core.scene.replay.ReplayMapCapture;
import com.habitrain.core.scene.replay.ReplayVoiceData;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/**
 * Per-world 3D archive stored under {@code <world>/habitrain/replay-archive/}.
 * Accessed exclusively on the archive I/O thread.
 *
 * <p>Uses a two-tier hot/cold storage layout:
 * <ul>
 *   <li><b>Hot tier</b> ({@code rounds/}, {@code maps/}, {@code voice/}, default 5 GiB): serves all
 *       in-game replay lookups, board hydration, voice, and visual streams.</li>
 *   <li><b>Cold tier</b> ({@code cold/{rounds,maps,voice,staging}/}, default 30 GiB): receives rounds
 *       demoted from the hot tier when hot quota is exceeded and buffers them for scheduled,
 *       password-authenticated remote export.</li>
 * </ul>
 * Corrupted {@code .round} files (and their paired {@code .voice} files) are quarantined into
 * {@code quarantine/} rather than permanently locking orphan {@code .map} cleanup or LRU eviction
 * (Defect #13 fix).</p>
 */
final class ReplayArchive {
    static final long GIB = 1L << 30, DEFAULT_LIMIT = 5 * GIB, MAX_LIMIT = 1024 * GIB;
    static final long DEFAULT_COLD_LIMIT = ReplayColdPolicy.DEFAULT_COLD_LIMIT;
    private static final int MAGIC = 0x48525031;
    private static final int VISUAL_MAGIC = 0x48525032;
    private final Map<UUID, Integer> visualSummaries = new HashMap<>();
    private final Map<UUID, Map<UUID, StreamRange>> visualIndex = new HashMap<>();
    private record StreamRange(long offset, int length) {}
    private static final int MAX_SUMMARY = ReplayPackets.MAX_SUMMARY;
    private static final int MAX_PATCH = ReplayPackets.MAX_SECTION_BYTES;
    private static final int HEADER_BYTES = Integer.BYTES + Long.BYTES + Short.BYTES + 64;

    private final Path root, rounds, maps, voice, quarantine, config, voiceConfig;
    private final Path coldRoot, coldRounds, coldMaps, coldVoice, coldStaging;
    private final Map<UUID, Entry> entries = new HashMap<>();
    private final Map<String, Long> mapSizes = new HashMap<>();
    private final Map<UUID, Entry> coldEntries = new HashMap<>();
    private final Map<String, Long> coldMapSizes = new HashMap<>();
    private final Set<UUID> pinnedColdRounds = new HashSet<>();
    private final Set<UUID> quarantined = new HashSet<>();
    private ReplayColdPolicy coldPolicy = ReplayColdPolicy.defaults();
    private long limit = DEFAULT_LIMIT, bytes, quarantinedBytes;
    private long coldLimit = DEFAULT_COLD_LIMIT, coldBytes;
    private boolean recordVoice = true;

    private record Entry(UUID id, Path file, long when, String map, long bytes, long voiceBytes) {}
    record BoardSummary(ReplayPackets.LastMatchSummaryS2C packet, String digest) {}
    record LatestEntry(UUID id, ReplayPackets.LastMatchSummaryS2C packet, ReplayMapCapture.Result map, byte[] voice) {}
    record ColdRoundFile(UUID id, long when, String mapHash, Path roundFile, Path voiceFile,
                         long roundBytes, long voiceBytes) {}
    record ColdBatchSelection(LocalDate batchDate, List<ColdRoundFile> rounds,
                              Map<String, Path> mapFiles, long rawBytes) {}
    private Entry cachedEntry;
    private BoardSummary cachedSummary;

    ReplayArchive(Path root) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        rounds = this.root.resolve("rounds");
        maps = this.root.resolve("maps");
        voice = this.root.resolve("voice");
        quarantine = this.root.resolve("quarantine");
        config = this.root.resolve("limit-bytes.txt");
        voiceConfig = this.root.resolve("record-voice.txt");
        coldRoot = this.root.resolve("cold");
        coldRounds = coldRoot.resolve("rounds");
        coldMaps = coldRoot.resolve("maps");
        coldVoice = coldRoot.resolve("voice");
        coldStaging = coldRoot.resolve("staging");
        for (Path directory : List.of(this.root, rounds, maps, voice, quarantine,
                coldRoot, coldRounds, coldMaps, coldVoice, coldStaging)) {
            Files.createDirectories(directory);
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new IOException("Invalid replay directory");
        }
        if (Files.isRegularFile(config, NOFOLLOW_LINKS) && Files.size(config) <= 32) {
            try {
                long saved = Long.parseLong(Files.readString(config).strip());
                if (validLimit(saved)) limit = saved;
            } catch (NumberFormatException ignored) {}
        }
        if (Files.isRegularFile(voiceConfig, NOFOLLOW_LINKS) && Files.size(voiceConfig) <= 32) {
            recordVoice = !Files.readString(voiceConfig).strip().equalsIgnoreCase("false");
        }
        coldPolicy = ReplayColdPolicy.load(this.root);
        coldLimit = coldPolicy.coldLimitBytes();
        try (Stream<Path> list = Files.list(quarantine)) {
            for (Path p : list.toList()) {
                if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) continue;
                quarantinedBytes += Files.size(p);
                String name = p.getFileName().toString();
                if (name.endsWith(".round")) {
                    try { quarantined.add(UUID.fromString(name.substring(0, name.length() - 6))); }
                    catch (IllegalArgumentException ignored) {}
                }
            }
        }
        scanColdTier();
        try (Stream<Path> list = Files.list(maps)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (name.matches("(?:[0-9a-f]{64}\\.map|[0-9a-f-]{36}\\.round)\\.part")
                        && Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(p);
                    continue;
                }
                if (name.matches("[0-9a-f]{64}\\.map") && Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    long n = Files.size(p);
                    mapSizes.put(name.substring(0, 64), n);
                    bytes += n;
                }
            }
        }
        try (Stream<Path> list = Files.list(voice)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (name.matches("[0-9a-f-]{36}\\.voice\\.part") && Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(p);
                }
            }
        }
        try (Stream<Path> list = Files.list(rounds)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (name.matches("(?:[0-9a-f]{64}\\.map|[0-9a-f-]{36}\\.round)\\.part")
                        && Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(p);
                    continue;
                }
                if (!name.endsWith(".round") || !Files.isRegularFile(p, NOFOLLOW_LINKS)) continue;
                UUID id;
                try { id = UUID.fromString(name.substring(0, name.length() - 6)); }
                catch (IllegalArgumentException ignored) { continue; }
                if (!p.equals(roundPath(id))) continue;
                long n = Files.size(p);
                String map = null;
                long time = 0;
                try (var in = new DataInputStream(Files.newInputStream(p, NOFOLLOW_LINKS))) {
                    int magic = in.readInt();
                    if (magic == MAGIC || magic == VISUAL_MAGIC) {
                        time = in.readLong();
                        map = in.readUTF();
                        if (magic == VISUAL_MAGIC) {
                            int length = in.readInt();
                            if (length < 1 || length > MAX_SUMMARY || n < HEADER_BYTES + 8L + length) map = null;
                            else visualSummaries.put(id, length);
                        }
                    }
                } catch (EOFException | UTFDataFormatException ignored) {}
                Path vp = voicePath(id);
                if (map == null || !mapSizes.containsKey(map) || n <= HEADER_BYTES || n > MAX_SUMMARY + (long) HEADER_BYTES + (visualSummaries.containsKey(id) ? com.habitrain.core.network.replay.VisualTape.MAX_ROUND + (2L << 20) : 0L)) {
                    quarantineCorrupted(id, p, vp);
                    continue;
                }
                long voiceSize = 0;
                if (Files.isRegularFile(vp, NOFOLLOW_LINKS)) {
                    long vs = Files.size(vp);
                    if (vs > 0 && vs <= ReplayVoiceData.MAX_VOICE_BYTES) {
                        voiceSize = vs;
                    } else {
                        Files.deleteIfExists(vp);
                    }
                }
                entries.put(id, new Entry(id, p, time, map, n, voiceSize));
                bytes += n + voiceSize;
            }
        }
        maintainQuota(true);
    }

    private void quarantineCorrupted(UUID id, Path roundFile, Path voiceFile) {
        quarantined.add(id);
        long movedBytes = 0;
        try {
            long rSize = Files.size(roundFile);
            moveToQuarantine(roundFile, quarantine.resolve(roundFile.getFileName()));
            movedBytes += rSize;
        } catch (IOException failure) {
            LoggerFactory.getLogger(ReplayArchive.class).warn("Could not quarantine corrupted round {}", roundFile, failure);
        }
        if (Files.isRegularFile(voiceFile, NOFOLLOW_LINKS)) {
            try {
                long vSize = Files.size(voiceFile);
                moveToQuarantine(voiceFile, quarantine.resolve(voiceFile.getFileName()));
                movedBytes += vSize;
            } catch (IOException failure) {
                LoggerFactory.getLogger(ReplayArchive.class).warn("Could not quarantine corrupted voice {}", voiceFile, failure);
            }
        }
        quarantinedBytes += movedBytes;
        LoggerFactory.getLogger(ReplayArchive.class).warn(
                "Quarantined corrupted replay archive {} ({} bytes) so map cleanup and LRU quota remain unblocked",
                id, movedBytes);
    }

    private static void moveToQuarantine(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    Path root() { return root; }
    Path quarantineDir() { return quarantine; }
    Path coldRoot() { return coldRoot; }
    Path coldStagingDir() { return coldStaging; }
    long used() { return bytes; }
    long limit() { return limit; }
    long coldUsed() { return coldBytes; }
    long coldLimit() { return coldLimit; }
    int coldRoundCount() { return coldEntries.size(); }
    ReplayColdPolicy coldPolicy() { return coldPolicy; }
    boolean hasColdRound(UUID id) { return coldEntries.containsKey(id); }
    boolean recordVoice() { return recordVoice; }
    int roundCount() { return entries.size(); }
    int quarantinedCount() { return quarantined.size(); }
    long quarantinedBytes() { return quarantinedBytes; }
    static boolean validLimit(long value) { return value >= (1L << 20) && value <= MAX_LIMIT; }
    static boolean validColdLimit(long value) { return ReplayColdPolicy.validColdLimit(value); }

    void setLimit(long value) throws IOException {
        if (!validLimit(value)) throw new IllegalArgumentException("Invalid replay limit");
        atomicWrite(config, out -> out.writeBytes(Long.toString(value)));
        limit = value;
        maintainQuota(true);
    }

    void setColdLimit(long value) throws IOException {
        if (!validColdLimit(value)) throw new IllegalArgumentException("Invalid cold replay limit");
        setColdPolicy(coldPolicy.withColdLimit(value));
    }

    void setColdPolicy(ReplayColdPolicy policy) throws IOException {
        ReplayColdPolicy clean = policy.sanitized();
        ReplayColdPolicy.save(root, clean);
        coldPolicy = clean;
        coldLimit = clean.coldLimitBytes();
        maintainColdQuota(true);
    }

    void setRecordVoice(boolean enabled) throws IOException {
        atomicWrite(voiceConfig, out -> out.writeBytes(Boolean.toString(enabled)));
        recordVoice = enabled;
    }

    private void scanColdTier() throws IOException {
        try (Stream<Path> list = Files.list(coldStaging)) {
            for (Path p : list.toList()) {
                if (Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(p);
                }
            }
        }
        try (Stream<Path> list = Files.list(coldMaps)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (name.endsWith(".part") && Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(p);
                    continue;
                }
                if (name.matches("[0-9a-f]{64}\\.map") && Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    long n = Files.size(p);
                    coldMapSizes.put(name.substring(0, 64), n);
                    coldBytes += n;
                }
            }
        }
        try (Stream<Path> list = Files.list(coldVoice)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (name.endsWith(".part") && Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(p);
                }
            }
        }
        try (Stream<Path> list = Files.list(coldRounds)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (name.endsWith(".part") && Files.isRegularFile(p, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(p);
                    continue;
                }
                if (!name.endsWith(".round") || !Files.isRegularFile(p, NOFOLLOW_LINKS)) continue;
                UUID id;
                try { id = UUID.fromString(name.substring(0, name.length() - 6)); }
                catch (IllegalArgumentException ignored) { continue; }
                if (!p.equals(coldRoundPath(id))) continue;
                long n = Files.size(p);
                String map = null;
                long time = 0;
                boolean hasVisual = false;
                try (var in = new DataInputStream(Files.newInputStream(p, NOFOLLOW_LINKS))) {
                    int magic = in.readInt();
                    if (magic == MAGIC || magic == VISUAL_MAGIC) {
                        time = in.readLong();
                        map = in.readUTF();
                        if (magic == VISUAL_MAGIC) {
                            int length = in.readInt();
                            if (length < 1 || length > MAX_SUMMARY || n < HEADER_BYTES + 8L + length) map = null;
                            else hasVisual = true;
                        }
                    }
                } catch (EOFException | UTFDataFormatException ignored) {}
                Path vp = coldVoicePath(id);
                if (map == null || !coldMapSizes.containsKey(map) || n <= HEADER_BYTES
                        || n > MAX_SUMMARY + (long) HEADER_BYTES + (hasVisual ? com.habitrain.core.network.replay.VisualTape.MAX_ROUND + (2L << 20) : 0L)) {
                    quarantineCorrupted(id, p, vp);
                    continue;
                }
                long voiceSize = 0;
                if (Files.isRegularFile(vp, NOFOLLOW_LINKS)) {
                    long vs = Files.size(vp);
                    if (vs > 0 && vs <= ReplayVoiceData.MAX_VOICE_BYTES) {
                        voiceSize = vs;
                    } else {
                        Files.deleteIfExists(vp);
                    }
                }
                coldEntries.put(id, new Entry(id, p, time, map, n, voiceSize));
                coldBytes += n + voiceSize;
            }
        }
        maintainColdQuota(true);
    }

    void save(UUID id, long when, String map, byte[] summary, List<byte[]> patches) throws IOException {
        save(id, when, map, summary, patches, new byte[0]);
    }

    boolean save(UUID id, long when, String map, byte[] summary, List<byte[]> patches, byte[] voiceData) throws IOException {
        return save(id, when, map, summary, patches, voiceData, Map.of());
    }

    boolean save(UUID id, long when, String map, byte[] summary, List<byte[]> patches, byte[] voiceData, Map<UUID, byte[]> visuals) throws IOException {
        if (entries.containsKey(id)) return true;
        if (quarantined.contains(id)) return false;
        if (bytes > limit) {
            maintainQuota(true);
            if (bytes > limit) return false;
        }
        byte[] v = voiceData == null ? new byte[0] : voiceData;
        if (!map.matches("[0-9a-f]{64}") || summary.length < 1 || summary.length > MAX_SUMMARY ||
                patches.isEmpty() || patches.size() > ReplayMapManifest.MAX_SECTIONS || v.length > ReplayVoiceData.MAX_VOICE_BYTES) {
            throw new IOException("Invalid replay archive input");
        }
        long mapBytes = 4L + 8L * patches.size();
        for (byte[] patch : patches) {
            if (patch.length < 1 || patch.length > MAX_PATCH) throw new IOException("Invalid replay section size");
            mapBytes += patch.length;
        }
        long roundBytes = (long) HEADER_BYTES + summary.length;
        if (!visuals.isEmpty()) roundBytes += 8L + visuals.values().stream().mapToLong(data -> 20L + data.length).sum();
        long voiceBytes = v.length;
        if (roundBytes + voiceBytes + mapSizes.getOrDefault(map, mapBytes) > limit) return false;
        if (!mapSizes.containsKey(map)) {
            atomicWrite(mapPath(map), out -> {
                out.writeInt(patches.size());
                int offset = 4 + 8 * patches.size();
                for (byte[] patch : patches) {
                    out.writeInt(offset);
                    out.writeInt(patch.length);
                    offset += patch.length;
                }
                for (byte[] patch : patches) out.write(patch);
            });
            mapSizes.put(map, mapBytes);
            bytes += mapBytes;
        }
        Path file = roundPath(id);
        Path vFile = voicePath(id);
        try {
            if (voiceBytes > 0) {
                atomicWrite(vFile, out -> out.write(v));
            }
            atomicWrite(file, out -> {
                out.writeInt(visuals.isEmpty() ? MAGIC : VISUAL_MAGIC);
                out.writeLong(when);
                out.writeUTF(map);
                if (!visuals.isEmpty()) out.writeInt(summary.length);
                out.write(summary);
                if (!visuals.isEmpty()) {
                    out.writeInt(visuals.size());
                    for (var stream : visuals.entrySet()) {
                        out.writeLong(stream.getKey().getMostSignificantBits()); out.writeLong(stream.getKey().getLeastSignificantBits());
                        out.writeInt(stream.getValue().length); out.write(stream.getValue());
                    }
                }
            });
        } catch (IOException failure) {
            try { Files.deleteIfExists(vFile); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            try { dropOrphans(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        if (!visuals.isEmpty()) visualSummaries.put(id, summary.length);
        entries.put(id, new Entry(id, file, when, map, roundBytes, voiceBytes));
        bytes += roundBytes + voiceBytes;
        maintainQuota(false);
        return entries.containsKey(id);
    }

    byte[] summary(UUID id) throws IOException {
        Entry e = entries.get(id);
        if (e == null) return null;
        try (var in = Files.newInputStream(e.file, NOFOLLOW_LINKS)) {
            Integer length = visualSummaries.get(id);
            if (length != null) {
                in.skipNBytes(HEADER_BYTES + 4L);
                byte[] result = in.readNBytes(length);
                if (result.length != length) throw new EOFException();
                return result;
            }
            in.skipNBytes(HEADER_BYTES);
            byte[] contents = in.readNBytes(MAX_SUMMARY + 1);
            if (contents.length != e.bytes - HEADER_BYTES) throw new IOException("Wrong replay summary length");
            return contents;
        }
    }

    BoardSummary boardSummary(UUID id) throws IOException {
        Entry entry = entries.get(id);
        if (entry == null) return null;
        if (entry != cachedEntry) {
            byte[] bytes = summary(id);
            var packet = ReplayArchiveData.decode(bytes);
            packet.prepareBroadcast();
            cachedSummary = new BoardSummary(packet, ReplayArchiveData.digest(bytes));
            cachedEntry = entry;
        }
        return cachedSummary;
    }

    /**
     * Loads the most recently recorded complete round (summary, all map patches, and voice) for startup hydration.
     * Iterates archived rounds from newest to oldest, logging and skipping any corrupted round so an older
     * valid replay still hydrates the board.
     */
    LatestEntry loadLatest() throws IOException {
        if (entries.isEmpty()) return null;
        List<Entry> ordered = entries.values().stream()
                .sorted(Comparator.comparingLong(Entry::when).thenComparing(Entry::id).reversed())
                .toList();
        for (Entry candidate : ordered) {
            try {
                BoardSummary summary = boardSummary(candidate.id);
                if (summary == null || summary.packet() == null || summary.packet().replay().manifest() == null) {
                    LoggerFactory.getLogger(ReplayArchive.class)
                            .warn("Skipping replay {} during startup recovery: missing summary or map manifest", candidate.id);
                    continue;
                }
                ReplayMapManifest manifest = summary.packet().replay().manifest();
                int sectionCount = manifest.sections().size();
                BitSet all = new BitSet(sectionCount);
                all.set(0, sectionCount);
                Map<Integer, byte[]> sectionMap = sections(candidate.id, all);
                if (sectionMap == null || sectionMap.size() != sectionCount) {
                    LoggerFactory.getLogger(ReplayArchive.class)
                            .warn("Skipping replay {} during startup recovery: incomplete map sections", candidate.id);
                    continue;
                }
                List<byte[]> patches = new ArrayList<>(sectionCount);
                long totalBytes = 0L;
                boolean complete = true;
                for (int i = 0; i < sectionCount; i++) {
                    byte[] patch = sectionMap.get(i);
                    if (patch == null || patch.length == 0) {
                        complete = false;
                        break;
                    }
                    patches.add(patch);
                    totalBytes += patch.length;
                }
                if (!complete) {
                    LoggerFactory.getLogger(ReplayArchive.class)
                            .warn("Skipping replay {} during startup recovery: empty map patch", candidate.id);
                    continue;
                }
                byte[] voiceBytes;
                try {
                    voiceBytes = voice(candidate.id);
                } catch (IOException | RuntimeException voiceError) {
                    LoggerFactory.getLogger(ReplayArchive.class)
                            .warn("Voice track unreadable for replay {}; recovering 3D replay without voice",
                                    candidate.id, voiceError);
                    voiceBytes = new byte[0];
                }
                return new LatestEntry(
                        candidate.id,
                        summary.packet(),
                        new ReplayMapCapture.Result(manifest, List.copyOf(patches), totalBytes),
                        voiceBytes == null ? new byte[0] : voiceBytes);
            } catch (IOException | RuntimeException failure) {
                LoggerFactory.getLogger(ReplayArchive.class)
                        .warn("Skipping corrupted archived replay {} during startup recovery", candidate.id, failure);
            }
        }
        return null;
    }

    com.habitrain.core.network.replay.VisualPackets.Page visualPage(com.habitrain.core.network.replay.VisualPackets.Request request) throws IOException {
        var id = request.round(); var subject = request.subject(); int offset = request.offset();
        var entry = entries.get(id);
        int page = com.habitrain.core.network.replay.VisualTape.PAGE;
        if (offset < 0 || offset % page != 0) throw new IOException("Invalid visual page");
        var length = visualSummaries.get(id);
        if (entry != null && length != null) try (var file = new RandomAccessFile(entry.file.toFile(), "r")) {
            var ranges = visualIndex.get(id);
            if (ranges == null) {
                ranges = new HashMap<>(); file.seek(HEADER_BYTES + 4L + length);
                int count = file.readInt();
                if (count < 1 || count > 129) throw new IOException("Invalid visual tracks");
                for (int index = 0; index < count; index++) {
                    UUID key = new UUID(file.readLong(), file.readLong()); int size = file.readInt(); long start = file.getFilePointer();
                    if (size < 1 || size > com.habitrain.core.network.replay.VisualTape.MAX_STREAM + page || start + size > file.length() || ranges.put(key, new StreamRange(start, size)) != null) throw new IOException("Invalid visual track");
                    file.seek(start + size);
                }
                if (file.getFilePointer() != file.length()) throw new IOException("Invalid visual index");
                if (visualIndex.size() >= 32) visualIndex.clear();
                visualIndex.put(id, ranges);
            }
            var range = ranges.get(subject);
            if (range != null) {
                if (offset >= range.length) throw new IOException("Invalid visual offset");
                byte[] data = new byte[Math.min(page, range.length - offset)]; file.seek(range.offset + offset); file.readFully(data);
                return new com.habitrain.core.network.replay.VisualPackets.Page(id, subject, offset, range.length, data);
            }
        }
        return new com.habitrain.core.network.replay.VisualPackets.Page(id, subject, offset, entry == null ? -1 : 0, new byte[0]);
    }

    byte[] voice(UUID id) throws IOException {
        Entry e = entries.get(id);
        if (e == null) return null;
        if (e.voiceBytes == 0) return new byte[0];
        Path p = voicePath(id);
        if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) return new byte[0];
        try (var in = Files.newInputStream(p, NOFOLLOW_LINKS)) {
            byte[] contents = in.readNBytes(ReplayVoiceData.MAX_VOICE_BYTES + 1);
            if (contents.length != e.voiceBytes) throw new IOException("Wrong replay voice length");
            return contents;
        }
    }

    Map<Integer, byte[]> sections(UUID id, BitSet requested) throws IOException {
        Entry e = entries.get(id);
        if (e == null) return null;
        Path p = mapPath(e.map);
        if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) throw new IOException("Missing replay map");
        try (var file = new RandomAccessFile(p.toFile(), "r")) {
            int count = file.readInt();
            if (count < 1 || count > ReplayMapManifest.MAX_SECTIONS || requested.length() > count)
                throw new IOException("Invalid replay section index");
            Map<Integer, byte[]> parts = new LinkedHashMap<>();
            for (int index = requested.nextSetBit(0); index >= 0; index = requested.nextSetBit(index + 1)) {
                file.seek(4L + 8L * index);
                int offset = file.readInt(), length = file.readInt();
                if (offset < 4 + 8 * count || length < 1 || length > MAX_PATCH
                        || (long) offset + length > file.length()) throw new IOException("Invalid replay map offset");
                byte[] data = new byte[length];
                file.seek(offset);
                file.readFully(data);
                parts.put(index, data);
            }
            return parts;
        }
    }

    private void maintainQuota(boolean cleanOrphans) {
        try {
            if (cleanOrphans) dropOrphans();
            prune();
        } catch (IOException failure) {
            LoggerFactory.getLogger(ReplayArchive.class).warn("Could not clean replay archive {}", root, failure);
        }
    }

    private void maintainColdQuota(boolean cleanOrphans) {
        try {
            if (cleanOrphans) dropColdOrphans();
            pruneCold();
        } catch (IOException failure) {
            LoggerFactory.getLogger(ReplayArchive.class).warn("Could not clean cold replay archive {}", coldRoot, failure);
        }
    }

    private void prune() throws IOException {
        if (bytes <= limit) return;
        var oldest = entries.values().stream().sorted(Comparator.comparingLong(Entry::when).thenComparing(Entry::id)).toList();
        var references = references();
        for (Entry entry : oldest) {
            if (bytes <= limit) break;
            boolean demoted = false;
            if (coldLimit > 0 && !coldEntries.containsKey(entry.id)) {
                long coldMapDelta = coldMapSizes.containsKey(entry.map) ? 0L : mapSizes.getOrDefault(entry.map, 0L);
                long neededCold = entry.bytes + entry.voiceBytes + coldMapDelta;
                if (neededCold <= coldLimit) {
                    if (entry.voiceBytes == 0) {
                        // Preserve blocker semantics if voicePath is unexpectedly occupied
                        Files.deleteIfExists(voicePath(entry.id));
                    }
                    demoteToCold(entry);
                    demoted = true;
                }
            }
            if (!demoted) {
                Files.deleteIfExists(voicePath(entry.id));
                if (entry.voiceBytes != 0) {
                    bytes -= entry.voiceBytes;
                    entries.put(entry.id, new Entry(entry.id, entry.file, entry.when, entry.map, entry.bytes, 0));
                }
                Files.deleteIfExists(entry.file);
            }
            entries.remove(entry.id);
            if (cachedEntry != null && entry.id.equals(cachedEntry.id)) {
                cachedEntry = null;
                cachedSummary = null;
            }
            visualSummaries.remove(entry.id); visualIndex.remove(entry.id);
            bytes -= entry.bytes + (demoted ? entry.voiceBytes : 0L);
            if (references.merge(entry.map, -1, Integer::sum) == 0) dropMap(entry.map);
        }
        pruneCold();
    }

    private void demoteToCold(Entry entry) throws IOException {
        boolean copiedMap = false;
        long mapSize = 0L;
        if (!coldMapSizes.containsKey(entry.map)) {
            Path srcMap = mapPath(entry.map);
            Path dstMap = coldMapPath(entry.map);
            copyAtomic(srcMap, dstMap);
            mapSize = mapSizes.getOrDefault(entry.map, Files.size(dstMap));
            coldMapSizes.put(entry.map, mapSize);
            coldBytes += mapSize;
            copiedMap = true;
        }
        Path srcVoice = voicePath(entry.id);
        Path dstVoice = coldVoicePath(entry.id);
        boolean movedVoice = false;
        try {
            if (entry.voiceBytes > 0 && Files.isRegularFile(srcVoice, NOFOLLOW_LINKS)) {
                moveAtomic(srcVoice, dstVoice);
                movedVoice = true;
            }
            Path dstRound = coldRoundPath(entry.id);
            moveAtomic(entry.file, dstRound);
            coldEntries.put(entry.id, new Entry(entry.id, dstRound, entry.when, entry.map, entry.bytes, entry.voiceBytes));
            coldBytes += entry.bytes + entry.voiceBytes;
        } catch (IOException failure) {
            if (movedVoice) {
                try { moveAtomic(dstVoice, srcVoice); }
                catch (IOException rollbackErr) { failure.addSuppressed(rollbackErr); }
            }
            if (copiedMap) {
                try {
                    Files.deleteIfExists(coldMapPath(entry.map));
                    coldMapSizes.remove(entry.map);
                    coldBytes -= mapSize;
                } catch (IOException rollbackErr) { failure.addSuppressed(rollbackErr); }
            }
            throw failure;
        }
    }

    private void pruneCold() throws IOException {
        if (coldBytes <= coldLimit) return;
        var oldest = coldEntries.values().stream()
                .sorted(Comparator.comparingLong(Entry::when).thenComparing(Entry::id)).toList();
        var references = coldReferences();
        for (Entry entry : oldest) {
            if (coldBytes <= coldLimit) break;
            if (pinnedColdRounds.contains(entry.id)) continue;
            Files.deleteIfExists(coldVoicePath(entry.id));
            if (entry.voiceBytes != 0) {
                coldBytes -= entry.voiceBytes;
                coldEntries.put(entry.id, new Entry(entry.id, entry.file, entry.when, entry.map, entry.bytes, 0));
            }
            Files.deleteIfExists(entry.file);
            coldEntries.remove(entry.id);
            coldBytes -= entry.bytes;
            if (references.merge(entry.map, -1, Integer::sum) == 0) dropColdMap(entry.map);
        }
    }

    ColdBatchSelection selectColdBatch(long maxBatchBytes, ZoneId zone) {
        if (coldEntries.isEmpty()) return null;
        long cap = Math.max(1L, maxBatchBytes);
        List<Entry> ordered = coldEntries.values().stream()
                .filter(e -> !pinnedColdRounds.contains(e.id))
                .sorted(Comparator.comparingLong(Entry::when).thenComparing(Entry::id))
                .toList();
        if (ordered.isEmpty()) return null;

        LocalDate targetDate = null;
        List<ColdRoundFile> selected = new ArrayList<>();
        Map<String, Path> selectedMaps = new LinkedHashMap<>();
        long runningBytes = 0L;

        for (Entry e : ordered) {
            Path mapFile = coldMapPath(e.map);
            if (!Files.isRegularFile(e.file, NOFOLLOW_LINKS) || !Files.isRegularFile(mapFile, NOFOLLOW_LINKS)) {
                continue;
            }
            LocalDate date = Instant.ofEpochMilli(Math.max(0L, e.when)).atZone(zone).toLocalDate();
            if (targetDate == null) {
                targetDate = date;
            } else if (!date.equals(targetDate)) {
                break;
            }
            long mapAdd = selectedMaps.containsKey(e.map) ? 0L : coldMapSizes.getOrDefault(e.map, 0L);
            long add = e.bytes + e.voiceBytes + mapAdd;
            if (!selected.isEmpty() && runningBytes + add > cap) {
                break;
            }
            Path voiceFile = (e.voiceBytes > 0 && Files.isRegularFile(coldVoicePath(e.id), NOFOLLOW_LINKS))
                    ? coldVoicePath(e.id) : null;
            selectedMaps.putIfAbsent(e.map, mapFile);
            selected.add(new ColdRoundFile(e.id, e.when, e.map, e.file, voiceFile, e.bytes, voiceFile != null ? e.voiceBytes : 0L));
            runningBytes += add;
        }
        if (selected.isEmpty() || targetDate == null) return null;
        for (ColdRoundFile round : selected) {
            pinnedColdRounds.add(round.id());
        }
        return new ColdBatchSelection(targetDate, List.copyOf(selected), Map.copyOf(selectedMaps), runningBytes);
    }

    void unpinColdRounds(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return;
        pinnedColdRounds.removeAll(ids);
        maintainColdQuota(false);
    }

    int deleteColdRounds(Collection<UUID> ids) throws IOException {
        if (ids == null || ids.isEmpty()) return 0;
        int deleted = 0;
        var references = coldReferences();
        for (UUID id : ids) {
            pinnedColdRounds.remove(id);
            Entry entry = coldEntries.get(id);
            if (entry == null) continue;
            Files.deleteIfExists(coldVoicePath(id));
            if (entry.voiceBytes != 0) {
                coldBytes -= entry.voiceBytes;
                coldEntries.put(id, new Entry(entry.id, entry.file, entry.when, entry.map, entry.bytes, 0));
            }
            Files.deleteIfExists(entry.file);
            coldEntries.remove(id);
            coldBytes -= entry.bytes;
            deleted++;
            if (references.merge(entry.map, -1, Integer::sum) == 0) {
                dropColdMap(entry.map);
            }
        }
        maintainColdQuota(false);
        return deleted;
    }

    private Map<String, Integer> references() {
        Map<String, Integer> count = new HashMap<>();
        for (Entry entry : entries.values()) count.merge(entry.map, 1, Integer::sum);
        return count;
    }

    private Map<String, Integer> coldReferences() {
        Map<String, Integer> count = new HashMap<>();
        for (Entry entry : coldEntries.values()) count.merge(entry.map, 1, Integer::sum);
        return count;
    }

    private void dropOrphans() throws IOException {
        var referenced = references();
        for (String map : List.copyOf(mapSizes.keySet())) {
            if (!referenced.containsKey(map)) dropMap(map);
        }
        try (Stream<Path> list = Files.list(voice)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (!name.endsWith(".voice") || !Files.isRegularFile(p, NOFOLLOW_LINKS)) continue;
                try {
                    UUID id = UUID.fromString(name.substring(0, name.length() - 6));
                    if (!entries.containsKey(id)) Files.deleteIfExists(p);
                } catch (IllegalArgumentException ignored) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private void dropColdOrphans() throws IOException {
        var referenced = coldReferences();
        for (String map : List.copyOf(coldMapSizes.keySet())) {
            if (!referenced.containsKey(map)) dropColdMap(map);
        }
        try (Stream<Path> list = Files.list(coldVoice)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (!name.endsWith(".voice") || !Files.isRegularFile(p, NOFOLLOW_LINKS)) continue;
                try {
                    UUID id = UUID.fromString(name.substring(0, name.length() - 6));
                    if (!coldEntries.containsKey(id)) Files.deleteIfExists(p);
                } catch (IllegalArgumentException ignored) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private void dropMap(String hash) throws IOException {
        Files.deleteIfExists(mapPath(hash));
        Long removed = mapSizes.remove(hash);
        if (removed != null) bytes -= removed;
    }

    private void dropColdMap(String hash) throws IOException {
        Files.deleteIfExists(coldMapPath(hash));
        Long removed = coldMapSizes.remove(hash);
        if (removed != null) coldBytes -= removed;
    }

    private Path mapPath(String hash) { return maps.resolve(hash + ".map"); }
    private Path roundPath(UUID id) { return rounds.resolve(id + ".round"); }
    private Path voicePath(UUID id) { return voice.resolve(id + ".voice"); }
    private Path coldMapPath(String hash) { return coldMaps.resolve(hash + ".map"); }
    private Path coldRoundPath(UUID id) { return coldRounds.resolve(id + ".round"); }
    private Path coldVoicePath(UUID id) { return coldVoice.resolve(id + ".voice"); }

    private static void moveAtomic(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, ATOMIC_MOVE, REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(src, dst, REPLACE_EXISTING);
        }
    }

    private static void copyAtomic(Path src, Path dst) throws IOException {
        Path tmp = dst.resolveSibling(dst.getFileName() + ".part");
        Files.deleteIfExists(tmp);
        try {
            Files.copy(src, tmp, REPLACE_EXISTING);
            moveAtomic(tmp, dst);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @FunctionalInterface private interface Output { void write(DataOutputStream stream) throws IOException; }

    private static void atomicWrite(Path name, Output output) throws IOException {
        Path tmp = name.resolveSibling(name.getFileName() + ".part");
        Files.deleteIfExists(tmp);
        try {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW)))) {
                output.write(out);
            }
            try { Files.move(tmp, name, ATOMIC_MOVE, REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException fallback) { Files.move(tmp, name, REPLACE_EXISTING); }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}

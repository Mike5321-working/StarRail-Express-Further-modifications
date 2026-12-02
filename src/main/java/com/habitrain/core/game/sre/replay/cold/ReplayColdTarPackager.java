package com.habitrain.core.game.sre.replay.cold;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/**
 * Pure Java POSIX USTAR {@code .tar.gz} archiver for cold replay batches.
 *
 * <p>Produces standard GNU/Python-compatible {@code .tar.gz} archives with zero third-party
 * dependencies while streaming SHA-256 computation and honoring cancellation checks.</p>
 */
public final class ReplayColdTarPackager {
    private static final int TAR_BLOCK = 512;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private ReplayColdTarPackager() {}

    public record RoundInput(UUID id, long finishedAtMs, String mapHash,
                             Path roundFile, Path voiceFile,
                             long roundBytes, long voiceBytes) {}

    public record PackagedBatch(String batchId, LocalDate batchDate, String archiveFilename,
                                Path archiveFile, long archiveBytes, String sha256Hex,
                                String manifestJson, List<RoundMeta> rounds) {}

    public record RoundMeta(String id, long finishedAtMs, String finishedAtIso, String dateInZone,
                            String mapHash, long roundBytes, long voiceBytes, boolean hasVoice) {}

    public static PackagedBatch packageBatch(
            Path stagingDir,
            String batchId,
            LocalDate batchDate,
            ZoneId serverZone,
            int compressionLevel,
            List<RoundInput> rounds,
            Map<String, Path> mapFiles,
            BooleanSupplier cancelled
    ) throws IOException {
        Files.createDirectories(stagingDir);
        List<RoundMeta> roundMetas = new ArrayList<>(rounds.size());
        long earliestMs = Long.MAX_VALUE;
        for (RoundInput r : rounds) {
            if (r.finishedAtMs() < earliestMs) earliestMs = r.finishedAtMs();
            Instant inst = Instant.ofEpochMilli(Math.max(0L, r.finishedAtMs()));
            ZonedDateTime zdt = ZonedDateTime.ofInstant(inst, serverZone);
            roundMetas.add(new RoundMeta(
                    r.id().toString(),
                    r.finishedAtMs(),
                    zdt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    zdt.toLocalDate().toString(),
                    r.mapHash(),
                    r.roundBytes(),
                    r.voiceBytes(),
                    r.voiceFile() != null && r.voiceBytes() > 0
            ));
        }

        Instant createdAt = Instant.now();
        String timeTag = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)
                .format(ZonedDateTime.ofInstant(
                        Instant.ofEpochMilli(earliestMs == Long.MAX_VALUE ? createdAt.toEpochMilli() : Math.max(0L, earliestMs)),
                        serverZone));
        String archiveFilename = "replays_" + timeTag + "_" + batchId + ".tar.gz";

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", 1);
        manifest.put("batchId", batchId);
        manifest.put("batchDate", batchDate.toString());
        manifest.put("createdAtUtc", createdAt.toString());
        manifest.put("serverZone", serverZone.getId());
        manifest.put("roundCount", roundMetas.size());
        manifest.put("mapCount", mapFiles.size());
        manifest.put("rounds", roundMetas);
        String manifestJson = GSON.toJson(manifest);
        byte[] manifestBytes = manifestJson.getBytes(StandardCharsets.UTF_8);

        Path partFile = stagingDir.resolve(batchId + ".tar.gz.part");
        Path finalFile = stagingDir.resolve(batchId + ".tar.gz");
        Files.deleteIfExists(partFile);
        Files.deleteIfExists(finalFile);

        MessageDigest sha256 = newSha256();
        boolean completed = false;
        try {
            try (OutputStream fileOut = new BufferedOutputStream(Files.newOutputStream(partFile, StandardOpenOption.CREATE_NEW), 64 * 1024);
                 DigestOutputStream digestOut = new DigestOutputStream(fileOut, sha256);
                 GZIPOutputStream gzipOut = new ConfigurableGzipOutputStream(digestOut, compressionLevel);
                 TarWriter tar = new TarWriter(gzipOut)) {

                long nowSec = createdAt.getEpochSecond();
                tar.writeBytes("manifest.json", manifestBytes, nowSec);

                for (Map.Entry<String, Path> entry : mapFiles.entrySet()) {
                    checkNotCancelled(cancelled);
                    Path mapFile = entry.getValue();
                    if (!Files.isRegularFile(mapFile, NOFOLLOW_LINKS)) {
                        throw new IOException("Missing cold map file: " + entry.getKey());
                    }
                    tar.writeFile("maps/" + entry.getKey() + ".map", mapFile, nowSec, cancelled);
                }

                for (RoundInput round : rounds) {
                    checkNotCancelled(cancelled);
                    if (!Files.isRegularFile(round.roundFile(), NOFOLLOW_LINKS)) {
                        throw new IOException("Missing cold round file: " + round.id());
                    }
                    long mtimeSec = Math.max(0L, round.finishedAtMs() / 1000L);
                    tar.writeFile("rounds/" + round.id() + ".round", round.roundFile(), mtimeSec, cancelled);
                    if (round.voiceFile() != null && Files.isRegularFile(round.voiceFile(), NOFOLLOW_LINKS)) {
                        tar.writeFile("voice/" + round.id() + ".voice", round.voiceFile(), mtimeSec, cancelled);
                    }
                }
                tar.finish();
            }
            checkNotCancelled(cancelled);
            long archiveBytes = Files.size(partFile);
            try {
                Files.move(partFile, finalFile, ATOMIC_MOVE, REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(partFile, finalFile, REPLACE_EXISTING);
            }
            completed = true;
            return new PackagedBatch(
                    batchId,
                    batchDate,
                    archiveFilename,
                    finalFile,
                    archiveBytes,
                    toHex(sha256.digest()),
                    manifestJson,
                    List.copyOf(roundMetas)
            );
        } finally {
            if (!completed) {
                try { Files.deleteIfExists(partFile); } catch (IOException ignored) {}
                try { Files.deleteIfExists(finalFile); } catch (IOException ignored) {}
            }
        }
    }

    private static void checkNotCancelled(BooleanSupplier cancelled) throws IOException {
        if (cancelled != null && cancelled.getAsBoolean()) {
            throw new InterruptedIOException("Cold replay packaging cancelled");
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static final class ConfigurableGzipOutputStream extends GZIPOutputStream {
        ConfigurableGzipOutputStream(OutputStream out, int level) throws IOException {
            super(out, 64 * 1024);
            this.def.setLevel(Math.max(0, Math.min(9, level)));
        }
    }

    /** Minimal, strict POSIX USTAR writer. */
    private static final class TarWriter implements Closeable {
        private final OutputStream out;
        private final byte[] ioBuf = new byte[64 * 1024];
        private final byte[] zeroPad = new byte[TAR_BLOCK];
        private boolean finished;

        TarWriter(OutputStream out) {
            this.out = out;
        }

        void writeBytes(String entryName, byte[] data, long mtimeSec) throws IOException {
            writeHeader(entryName, data.length, mtimeSec);
            if (data.length > 0) {
                out.write(data);
                padToBlock(data.length);
            }
        }

        void writeFile(String entryName, Path file, long mtimeSec, BooleanSupplier cancelled) throws IOException {
            long size = Files.size(file);
            writeHeader(entryName, size, mtimeSec);
            long remaining = size;
            try (InputStream in = new BufferedInputStream(Files.newInputStream(file, NOFOLLOW_LINKS), 64 * 1024)) {
                while (remaining > 0) {
                    checkNotCancelled(cancelled);
                    int want = (int) Math.min(ioBuf.length, remaining);
                    int n = in.read(ioBuf, 0, want);
                    if (n < 0) {
                        throw new EOFException("File shrank while archiving: " + entryName);
                    }
                    out.write(ioBuf, 0, n);
                    remaining -= n;
                }
            }
            padToBlock(size);
        }

        void finish() throws IOException {
            if (finished) return;
            finished = true;
            // Two consecutive 512-byte zero blocks mark end-of-archive.
            out.write(zeroPad);
            out.write(zeroPad);
            out.flush();
        }

        @Override
        public void close() throws IOException {
            if (!finished) {
                finish();
            }
        }

        private void padToBlock(long size) throws IOException {
            int rem = (int) (size % TAR_BLOCK);
            if (rem != 0) {
                out.write(zeroPad, 0, TAR_BLOCK - rem);
            }
        }

        private void writeHeader(String entryName, long size, long mtimeSec) throws IOException {
            byte[] header = new byte[TAR_BLOCK];
            byte[] nameBytes = entryName.getBytes(StandardCharsets.UTF_8);
            if (nameBytes.length > 100) {
                // Split into USTAR prefix (155) + name (100) at '/'
                int split = entryName.lastIndexOf('/');
                if (split <= 0) {
                    throw new IOException("TAR entry name too long: " + entryName);
                }
                byte[] prefixBytes = entryName.substring(0, split).getBytes(StandardCharsets.UTF_8);
                byte[] baseBytes = entryName.substring(split + 1).getBytes(StandardCharsets.UTF_8);
                if (prefixBytes.length > 155 || baseBytes.length > 100) {
                    throw new IOException("TAR entry path exceeds USTAR limits: " + entryName);
                }
                System.arraycopy(baseBytes, 0, header, 0, baseBytes.length);
                System.arraycopy(prefixBytes, 0, header, 345, prefixBytes.length);
            } else {
                System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
            }

            writeOctal(header, 100, 8, 0644L); // mode
            writeOctal(header, 108, 8, 0L);    // uid
            writeOctal(header, 116, 8, 0L);    // gid
            writeOctal(header, 124, 12, size); // size (up to 8 GiB in octal)
            writeOctal(header, 136, 12, Math.max(0L, mtimeSec)); // mtime

            // Checksum field filled with spaces during computation
            Arrays.fill(header, 148, 156, (byte) ' ');
            header[156] = (byte) '0'; // regular file

            // POSIX ustar magic + version
            byte[] magic = "ustar\0".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(magic, 0, header, 257, magic.length);
            header[263] = '0';
            header[264] = '0';

            long checksum = 0;
            for (byte b : header) {
                checksum += (b & 0xFF);
            }
            writeChecksum(header, 148, checksum);
            out.write(header);
        }

        private static void writeOctal(byte[] dst, int offset, int length, long value) throws IOException {
            if (value < 0) {
                throw new IOException("Negative TAR header field: " + value);
            }
            String oct = Long.toOctalString(value);
            if (oct.length() > length - 1) {
                // Base-256 encoding for sizes > 8 GiB
                dst[offset] = (byte) 0x80;
                for (int i = length - 1; i >= 1; i--) {
                    dst[offset + i] = (byte) (value & 0xFF);
                    value >>>= 8;
                }
                return;
            }
            int pad = (length - 1) - oct.length();
            for (int i = 0; i < pad; i++) {
                dst[offset + i] = (byte) '0';
            }
            for (int i = 0; i < oct.length(); i++) {
                dst[offset + pad + i] = (byte) oct.charAt(i);
            }
            dst[offset + length - 1] = 0;
        }

        private static void writeChecksum(byte[] dst, int offset, long value) {
            String oct = Long.toOctalString(value);
            int digits = 6;
            int pad = Math.max(0, digits - oct.length());
            for (int i = 0; i < pad; i++) {
                dst[offset + i] = (byte) '0';
            }
            int copyLen = Math.min(digits, oct.length());
            for (int i = 0; i < copyLen; i++) {
                dst[offset + pad + i] = (byte) oct.charAt(i);
            }
            dst[offset + 6] = 0;
            dst[offset + 7] = (byte) ' ';
        }
    }
}

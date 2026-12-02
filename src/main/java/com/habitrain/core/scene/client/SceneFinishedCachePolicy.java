package com.habitrain.core.scene.client;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * Pure, Minecraft-free finished-asset admission & disk-quota eviction helpers shared by
 * {@link SceneAssetCache} (network downloads, patch reconstructions, seed imports, and
 * startup maintenance) and headless unit tests.
 */
final class SceneFinishedCachePolicy {
    private SceneFinishedCachePolicy() {}

    /**
     * Atomically copies a verified seed file into the finished cache directory (leaving the
     * original seed file untouched), updates heat metadata, and runs disk-quota enforcement.
     */
    static void admitVerifiedSeedFile(
            Path seedFile,
            Path finishedTarget,
            String sha256,
            SceneCacheIndex index,
            Runnable enforceQuota
    ) throws IOException {
        Files.createDirectories(finishedTarget.getParent());
        Path temp = Files.createTempFile(finishedTarget.getParent(), ".seed-import-", ".tmp");
        try {
            Files.copy(seedFile, temp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(temp, finishedTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temp, finishedTarget, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        long now = System.currentTimeMillis();
        finishedTarget.toFile().setLastModified(now);
        if (index != null) {
            index.touch(sha256, now);
        }
        if (enforceQuota != null) {
            enforceQuota.run();
        }
    }

    /**
     * Evicts least-recently-used unprotected cache files until total bytes is within {@code quota}.
     */
    static long evictFilesUntilUnderQuota(
            File[] files,
            long total,
            long quota,
            Set<String> protectedHashes,
            SceneCacheIndex index,
            Function<File, String> hashExtractor
    ) {
        if (files == null || files.length == 0 || total <= quota) {
            return total;
        }
        List<File> candidates = new ArrayList<>(Arrays.asList(files));
        candidates.sort(Comparator.comparingLong(file -> {
            String h = hashExtractor.apply(file);
            return index != null ? index.lastUsed(h, file.lastModified()) : file.lastModified();
        }));
        for (File file : candidates) {
            if (total <= quota) break;
            String h = hashExtractor.apply(file);
            if (protectedHashes != null && protectedHashes.contains(h)) continue;
            long size = file.length();
            if (file.delete()) {
                total -= size;
            }
        }
        return total;
    }
}

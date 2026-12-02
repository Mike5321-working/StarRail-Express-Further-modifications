package com.habitrain.core.scene.client;

import com.habitrain.core.api.scene.asset.SceneAssetCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 整合包预置目录的索引语义：**只认内容哈希，不认文件名**。
 */
class SceneSeedIndexTest {

    @Test
    void oversizedSeedIsSkippedWithoutReadingItIntoMemory(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("oversized.hscene");
        try (java.io.RandomAccessFile oversized = new java.io.RandomAccessFile(file.toFile(), "rw")) {
            oversized.setLength((long) SceneAssetCodec.MAX_COMPRESSED_BYTES + 1);
        }
        SceneSeedIndex index = new SceneSeedIndex(dir.toFile());
        awaitReady(index);
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        byte[] zeros = new byte[1024 * 1024];
        for (int i = 0; i < 64; i++) digest.update(zeros);
        digest.update((byte) 0);
        assertNull(index.find(java.util.HexFormat.of().formatHex(digest.digest())),
                "超限种子不能被扫描器登记");
        assertTrue(Files.exists(file), "种子文件必须保留");
    }

    private static void awaitReady(SceneSeedIndex index) throws ReflectiveOperationException {
        Field scanStartedField = SceneSeedIndex.class.getDeclaredField("scanStarted");
        scanStartedField.setAccessible(true);
        ((AtomicBoolean) scanStartedField.get(index)).set(true);
        Method scanMethod = SceneSeedIndex.class.getDeclaredMethod("scan");
        scanMethod.setAccessible(true);
        scanMethod.invoke(index);
        assertTrue(index.isReady(), "扫描应当完成");
    }

    @Test
    void findsFileByContentHash(@TempDir Path dir) throws Exception {
        byte[] payload = "scene-bytes".getBytes();
        String hash = SceneAssetCodec.calculateSha256(payload);
        Files.write(dir.resolve("map1.hscene"), payload);

        SceneSeedIndex index = new SceneSeedIndex(dir.toFile());
        assertNull(index.find(hash), "扫描完成前不许命中——宁可去下载也不要卡住加载");
        awaitReady(index);

        File found = index.find(hash);
        assertNotNull(found);
        assertEquals("map1.hscene", found.getName());
        assertEquals(hash, SceneAssetCodec.calculateSha256(Files.readAllBytes(found.toPath())));
    }

    @Test
    void ignoresFileNameEvenWhenItLooksLikeAHash(@TempDir Path dir) throws Exception {
        String liedName = "a".repeat(64) + ".hscene";
        Files.write(dir.resolve(liedName), "not-that-hash".getBytes());

        SceneSeedIndex index = new SceneSeedIndex(dir.toFile());
        awaitReady(index);

        assertNull(index.find("a".repeat(64)), "文件名永远不作数");
        assertNotNull(index.find(SceneAssetCodec.calculateSha256("not-that-hash".getBytes())),
                "但它的真实内容哈希应当被登记");
    }

    @Test
    void rejectsNonSceneFilesAndEmptyDirectories(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("readme.txt"), "hello".getBytes());
        Files.write(dir.resolve("map.hscene"), "real".getBytes());

        SceneSeedIndex index = new SceneSeedIndex(dir.toFile());
        awaitReady(index);

        assertNull(index.find(SceneAssetCodec.calculateSha256("hello".getBytes())),
                "只登记 .hscene");
        assertNotNull(index.find(SceneAssetCodec.calculateSha256("real".getBytes())));
    }

    @Test
    void missingDirectoryIsNotAnError(@TempDir Path dir) throws Exception {
        SceneSeedIndex index = new SceneSeedIndex(new File(dir.toFile(), "nope"));
        awaitReady(index);
        assertNull(index.find("b".repeat(64)));
    }

    @Test
    void rejectedHashStaysRejected(@TempDir Path dir) throws Exception {
        byte[] payload = "seed".getBytes();
        String hash = SceneAssetCodec.calculateSha256(payload);
        Files.write(dir.resolve("bg.hscene"), payload);

        SceneSeedIndex index = new SceneSeedIndex(dir.toFile());
        awaitReady(index);
        assertNotNull(index.find(hash));

        index.reject(hash);
        assertNull(index.find(hash), "内容对不上的文件不该每次加载都再读一遍");
    }

    @Test
    void seedImportsEnforceFinishedCacheQuotaWhilePreservingSeedOriginals(@TempDir Path dir) throws Exception {
        Path seedDir = dir.resolve("seeds");
        Path cacheDir = dir.resolve("cache");
        Files.createDirectories(seedDir);
        Files.createDirectories(cacheDir);

        byte[] dataA = new byte[1024];
        byte[] dataB = new byte[1024];
        byte[] dataC = new byte[1024];
        java.util.Arrays.fill(dataA, (byte) 1);
        java.util.Arrays.fill(dataB, (byte) 2);
        java.util.Arrays.fill(dataC, (byte) 3);

        String hashA = SceneAssetCodec.calculateSha256(dataA);
        String hashB = SceneAssetCodec.calculateSha256(dataB);
        String hashC = SceneAssetCodec.calculateSha256(dataC);

        Path seedA = seedDir.resolve("map_a.hscene");
        Path seedB = seedDir.resolve("map_b.hscene");
        Path seedC = seedDir.resolve("map_c.hscene");
        Files.write(seedA, dataA);
        Files.write(seedB, dataB);
        Files.write(seedC, dataC);

        long[] clock = {1_000L};
        SceneCacheIndex cacheIndex = new SceneCacheIndex(cacheDir.resolve(SceneCacheIndex.FILE_NAME), () -> clock[0]);
        long quotaBytes = 2048L; // Enough for 2 assets, NOT 3

        java.util.function.Function<File, String> hashOf = f -> f.getName().endsWith(".hscene")
                ? f.getName().substring(0, f.getName().length() - ".hscene".length()) : f.getName();

        // Import A at t=1000
        SceneFinishedCachePolicy.admitVerifiedSeedFile(seedA, cacheDir.resolve(hashA + ".hscene"), hashA, cacheIndex, () -> {
            File[] files = cacheDir.toFile().listFiles(f -> f.isFile() && f.getName().endsWith(".hscene"));
            long total = 0;
            for (File f : files) total += f.length();
            SceneFinishedCachePolicy.evictFilesUntilUnderQuota(files, total, quotaBytes, java.util.Set.of(hashA), cacheIndex, hashOf);
        });
        assertTrue(Files.isRegularFile(cacheDir.resolve(hashA + ".hscene")));

        // Import B at t=2000 (both A and B fit within 2048 bytes)
        clock[0] = 2_000L;
        SceneFinishedCachePolicy.admitVerifiedSeedFile(seedB, cacheDir.resolve(hashB + ".hscene"), hashB, cacheIndex, () -> {
            File[] files = cacheDir.toFile().listFiles(f -> f.isFile() && f.getName().endsWith(".hscene"));
            long total = 0;
            for (File f : files) total += f.length();
            SceneFinishedCachePolicy.evictFilesUntilUnderQuota(files, total, quotaBytes, java.util.Set.of(hashB), cacheIndex, hashOf);
        });
        assertTrue(Files.isRegularFile(cacheDir.resolve(hashA + ".hscene")));
        assertTrue(Files.isRegularFile(cacheDir.resolve(hashB + ".hscene")));

        // Import C at t=3000 -> quota exceeded (3072 > 2048): oldest idle A copy is evicted, B & C remain
        clock[0] = 3_000L;
        SceneFinishedCachePolicy.admitVerifiedSeedFile(seedC, cacheDir.resolve(hashC + ".hscene"), hashC, cacheIndex, () -> {
            File[] files = cacheDir.toFile().listFiles(f -> f.isFile() && f.getName().endsWith(".hscene"));
            long total = 0;
            for (File f : files) total += f.length();
            SceneFinishedCachePolicy.evictFilesUntilUnderQuota(files, total, quotaBytes, java.util.Set.of(hashC), cacheIndex, hashOf);
        });

        assertFalse(Files.exists(cacheDir.resolve(hashA + ".hscene")),
                "Oldest idle finished cache copy must be evicted when seed import exceeds disk quota");
        assertTrue(Files.isRegularFile(cacheDir.resolve(hashB + ".hscene")));
        assertTrue(Files.isRegularFile(cacheDir.resolve(hashC + ".hscene")));

        // Original seed files in seedDir must NEVER be touched or deleted
        assertTrue(Files.isRegularFile(seedA));
        assertTrue(Files.isRegularFile(seedB));
        assertTrue(Files.isRegularFile(seedC));
    }
}

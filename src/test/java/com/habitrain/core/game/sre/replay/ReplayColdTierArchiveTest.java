package com.habitrain.core.game.sre.replay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ReplayColdTierArchiveTest {
    @TempDir Path tempDir;

    @Test void defaultsToFiveGiBHotAndThirtyGiBColdAndPersistsScramVerifierWithoutPlaintext() throws Exception {
        Path root = tempDir.resolve("archive");
        var archive = new ReplayArchive(root);
        assertEquals(5L * ReplayArchive.GIB, archive.limit());
        assertEquals(30L * ReplayArchive.GIB, archive.coldLimit());

        String secret = "哈比列车-SuperSecret#2026";
        ReplayColdPolicy updated = archive.coldPolicy()
                .withTransferEnabled(true)
                .withNewPassword(secret);
        archive.setColdPolicy(updated);

        String diskJson = Files.readString(ReplayColdPolicy.policyPath(root));
        assertFalse(diskJson.contains(secret), "cold-policy.json must never persist plaintext password");
        assertTrue(archive.coldPolicy().hasPassword());

        var reopened = new ReplayArchive(root);
        assertTrue(reopened.coldPolicy().transferEnabled());
        assertTrue(reopened.coldPolicy().hasPassword());

        var verifier = reopened.coldPolicy().verifierOrNull();
        assertNotNull(verifier);
        String msg = ReplayScramAuth.buildAuthMessage("docker-1", "clientNonce123456",
                verifier.saltBase64(), verifier.iterations(), "serverNonce654321");
        String proof = ReplayScramAuth.computeClientProofBase64(secret, verifier.saltBase64(), verifier.iterations(), msg);
        String expectedServerSig = ReplayScramAuth.computeExpectedServerSignatureBase64(secret, verifier.saltBase64(), verifier.iterations(), msg);
        assertEquals(expectedServerSig, ReplayScramAuth.verifyClientProofAndSign(verifier, msg, proof));
        assertNull(ReplayScramAuth.verifyClientProofAndSign(verifier, msg,
                ReplayScramAuth.computeClientProofBase64("wrong-password", verifier.saltBase64(), verifier.iterations(), msg)));
    }

    @Test void hotOverflowDemotesOldestRoundsToColdAndColdOverflowEvictsOldestUnpinned() throws Exception {
        Path root = tempDir.resolve("tiered");
        var archive = new ReplayArchive(root);
        archive.setLimit(1L << 20); // 1 MiB hot
        archive.setColdLimit(2L << 20); // 2 MiB cold

        byte[] section = new byte[256 * 1024];
        List<byte[]> twoSections = List.of(section, section); // ~512 KiB map
        byte[] summary = new byte[40 * 1024];
        byte[] voice = new byte[120 * 1024];

        ZoneId zone = ZoneId.of("Asia/Shanghai");
        long day1a = ZonedDateTime.of(2026, 12, 1, 10, 0, 0, 0, zone).toInstant().toEpochMilli();
        long day1b = ZonedDateTime.of(2026, 12, 1, 11, 0, 0, 0, zone).toInstant().toEpochMilli();
        long day2a = ZonedDateTime.of(2026, 12, 2, 9, 0, 0, 0, zone).toInstant().toEpochMilli();
        long day2b = ZonedDateTime.of(2026, 12, 2, 10, 0, 0, 0, zone).toInstant().toEpochMilli();

        UUID r1 = UUID.randomUUID();
        UUID r2 = UUID.randomUUID();
        UUID r3 = UUID.randomUUID();
        UUID r4 = UUID.randomUUID();
        String mapA = "a".repeat(64);
        String mapB = "b".repeat(64);
        String mapC = "c".repeat(64);

        assertTrue(archive.save(r1, day1a, mapA, summary, twoSections, voice));
        assertTrue(archive.save(r2, day1b, mapB, summary, twoSections, voice));
        // r2 forced r1 out of 1 MiB hot -> r1 should now be in cold!
        assertNull(archive.summary(r1));
        assertNotNull(archive.summary(r2));
        assertTrue(archive.hasColdRound(r1));
        assertEquals(1, archive.coldRoundCount());
        assertTrue(Files.isRegularFile(root.resolve("cold/rounds/" + r1 + ".round")));
        assertTrue(Files.isRegularFile(root.resolve("cold/voice/" + r1 + ".voice")));
        assertTrue(Files.isRegularFile(root.resolve("cold/maps/" + mapA + ".map")));

        // Survives restart
        var reopened = new ReplayArchive(root);
        assertNull(reopened.summary(r1));
        assertNotNull(reopened.summary(r2));
        assertTrue(reopened.hasColdRound(r1));
        assertEquals(archive.coldUsed(), reopened.coldUsed());

        // Push more rounds into cold
        assertTrue(reopened.save(r3, day2a, mapA, summary, twoSections, voice));
        // Pin r1 (as if active export is reading it) then shrink cold limit so r2 must be evicted instead of pinned r1
        var batch = reopened.selectColdBatch(10L << 20, zone);
        assertNotNull(batch);
        assertEquals(LocalDate.of(2026, 12, 1), batch.batchDate());
        assertEquals(List.of(r1, r2), batch.rounds().stream().map(ReplayArchive.ColdRoundFile::id).toList());

        // Saving r4 demotes r3 into cold; pinned r1/r2 are not deleted while pinned
        assertTrue(reopened.save(r4, day2b, mapC, summary, twoSections, voice));
        assertTrue(reopened.hasColdRound(r1));
        assertTrue(reopened.hasColdRound(r2));

        // Acknowledge deletion of batch (r1, r2) -> cold drops mapB (unreferenced) while keeping mapA for r3
        int deleted = reopened.deleteColdRounds(List.of(r1, r2));
        assertEquals(2, deleted);
        assertFalse(reopened.hasColdRound(r1));
        assertFalse(reopened.hasColdRound(r2));
        assertFalse(Files.exists(root.resolve("cold/maps/" + mapB + ".map")));
        assertTrue(reopened.hasColdRound(r3));
        assertTrue(Files.isRegularFile(root.resolve("cold/maps/" + mapA + ".map")));
    }

    @Test void scheduleWindowSupportsNormalAndOvernightRanges() {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        ReplayColdPolicy normal = new ReplayColdPolicy(
                ReplayColdPolicy.DEFAULT_COLD_LIMIT, true, true, 35401,
                true, 3 * 60, 6 * 60, "Asia/Shanghai",
                0, true, true, 6, 512, 20, true, "", 100_000, "", "");
        assertTrue(normal.isWithinScheduleWindow(ZonedDateTime.of(2026, 12, 2, 3, 0, 0, 0, shanghai).toInstant()));
        assertTrue(normal.isWithinScheduleWindow(ZonedDateTime.of(2026, 12, 2, 5, 59, 0, 0, shanghai).toInstant()));
        assertFalse(normal.isWithinScheduleWindow(ZonedDateTime.of(2026, 12, 2, 6, 0, 0, 0, shanghai).toInstant()));
        assertFalse(normal.isWithinScheduleWindow(ZonedDateTime.of(2026, 12, 2, 15, 0, 0, 0, shanghai).toInstant()));

        ReplayColdPolicy overnight = new ReplayColdPolicy(
                ReplayColdPolicy.DEFAULT_COLD_LIMIT, true, true, 35401,
                true, 23 * 60, 5 * 60, "Asia/Shanghai",
                0, true, true, 6, 512, 20, true, "", 100_000, "", "");
        assertTrue(overnight.isWithinScheduleWindow(ZonedDateTime.of(2026, 12, 2, 23, 30, 0, 0, shanghai).toInstant()));
        assertTrue(overnight.isWithinScheduleWindow(ZonedDateTime.of(2026, 12, 3, 2, 15, 0, 0, shanghai).toInstant()));
        assertFalse(overnight.isWithinScheduleWindow(ZonedDateTime.of(2026, 12, 3, 5, 0, 0, 0, shanghai).toInstant()));
        assertFalse(overnight.isWithinScheduleWindow(ZonedDateTime.of(2026, 12, 3, 12, 0, 0, 0, shanghai).toInstant()));

        ReplayColdPolicy disabledWindow = new ReplayColdPolicy(
                ReplayColdPolicy.DEFAULT_COLD_LIMIT, true, true, 35401,
                false, 3 * 60, 6 * 60, "UTC",
                0, true, true, 6, 512, 20, true, "", 100_000, "", "");
        assertTrue(disabledWindow.isWithinScheduleWindow(Instant.now()));
    }
}

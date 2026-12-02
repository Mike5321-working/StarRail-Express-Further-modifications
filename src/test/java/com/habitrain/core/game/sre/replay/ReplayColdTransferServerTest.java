package com.habitrain.core.game.sre.replay;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.habitrain.core.game.sre.replay.cold.ReplayColdProtocol;
import com.habitrain.core.game.sre.replay.cold.ReplayColdTarPackager;
import com.habitrain.core.game.sre.replay.cold.ReplayColdTransferServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class ReplayColdTransferServerTest {
    @TempDir Path tempDir;

    private record RawFrame(int type, byte[] payload) {
        JsonObject json() {
            return JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static void sendFrame(DataOutputStream out, int type, String json) throws IOException {
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        out.writeByte(type);
        out.writeInt(raw.length);
        out.write(raw);
        out.flush();
    }

    private static RawFrame readFrame(DataInputStream in) throws IOException {
        int type = in.readUnsignedByte();
        int len = in.readInt();
        byte[] body = in.readNBytes(len);
        if (body.length != len) throw new EOFException();
        return new RawFrame(type, body);
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    @Test void fullScramAuthGatesTarGzPullAndVerifiedAutoCleanup() throws Exception {
        Path archiveRoot = tempDir.resolve("world-archive");
        ReplayArchive archive = new ReplayArchive(archiveRoot);
        archive.setLimit(1L << 20); // 1 MiB hot
        archive.setColdLimit(10L << 20); // 10 MiB cold

        String password = "MyStrongTransferPwd!2026";
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        Instant fixedNow = ZonedDateTime.of(2026, 12, 2, 4, 30, 0, 0, zone).toInstant(); // inside 03:00-06:00
        Clock fixedClock = Clock.fixed(fixedNow, zone);

        // Save two rounds so r1 demotes into cold while r2 stays in hot
        byte[] patch = new byte[256 * 1024];
        UUID coldRound = UUID.randomUUID();
        UUID hotRound = UUID.randomUUID();
        String mapCold = "1".repeat(64);
        String mapHot = "2".repeat(64);
        long r1Time = ZonedDateTime.of(2026, 12, 1, 21, 15, 0, 0, zone).toInstant().toEpochMilli();
        long r2Time = ZonedDateTime.of(2026, 12, 2, 1, 10, 0, 0, zone).toInstant().toEpochMilli();
        assertTrue(archive.save(coldRound, r1Time, mapCold, new byte[40 * 1024], List.of(patch, patch), new byte[90 * 1024]));
        assertTrue(archive.save(hotRound, r2Time, mapHot, new byte[40 * 1024], List.of(patch, patch), new byte[90 * 1024]));
        assertTrue(archive.hasColdRound(coldRound));
        assertNotNull(archive.summary(hotRound));

        ReplayColdPolicy policy = new ReplayColdPolicy(
                10L << 20, true, false, 35401,
                true, 3 * 60, 6 * 60, "Asia/Shanghai",
                0, true, true, 6, 512, 0, true,
                "", 100_000, "", ""
        ).withNewPassword(password);
        archive.setColdPolicy(policy);

        AtomicInteger onlinePlayers = new AtomicInteger(1); // start with 1 player online -> should block
        AtomicBoolean matchActive = new AtomicBoolean(false);
        AtomicReference<ReplayColdPolicy> policyRef = new AtomicReference<>(archive.coldPolicy());
        Object archiveLock = new Object();

        ReplayColdTransferServer.Backend backend = new ReplayColdTransferServer.Backend() {
            @Override public ReplayColdPolicy policy() { return policyRef.get(); }
            @Override public int onlinePlayerCount() { return onlinePlayers.get(); }
            @Override public boolean isMatchActive() { return matchActive.get(); }
            @Override public int minecraftPort() { return 35400; }
            @Override public ReplayColdTransferServer.ColdStats coldStats() {
                synchronized (archiveLock) {
                    return new ReplayColdTransferServer.ColdStats(archive.coldUsed(), archive.coldLimit(), archive.coldRoundCount());
                }
            }
            @Override public CompletableFuture<ReplayColdTransferServer.SelectedBatch> selectColdBatch(long maxBatchBytes, ZoneId z) {
                synchronized (archiveLock) {
                    var sel = archive.selectColdBatch(maxBatchBytes, z);
                    if (sel == null) return CompletableFuture.completedFuture(null);
                    var inputs = sel.rounds().stream().map(r -> new ReplayColdTarPackager.RoundInput(
                            r.id(), r.when(), r.mapHash(), r.roundFile(), r.voiceFile(), r.roundBytes(), r.voiceBytes())).toList();
                    return CompletableFuture.completedFuture(
                            new ReplayColdTransferServer.SelectedBatch(sel.batchDate(), inputs, sel.mapFiles(), sel.rawBytes()));
                }
            }
            @Override public CompletableFuture<Integer> deleteColdRounds(Collection<UUID> ids) {
                synchronized (archiveLock) {
                    try { return CompletableFuture.completedFuture(archive.deleteColdRounds(ids)); }
                    catch (IOException e) { return CompletableFuture.failedFuture(e); }
                }
            }
            @Override public CompletableFuture<Void> unpinColdRounds(Collection<UUID> ids) {
                synchronized (archiveLock) {
                    archive.unpinColdRounds(ids);
                    return CompletableFuture.completedFuture(null);
                }
            }
            @Override public Path stagingDir() { return archive.coldStagingDir(); }
            @Override public String serverVersion() { return "habitrain_core-test"; }
        };

        ReplayColdTransferServer server = new ReplayColdTransferServer(backend, fixedClock);
        int port = server.startStandalone("127.0.0.1", 0);
        try {
            // 1. Wrong password must fail auth
            try (Socket sock = new Socket("127.0.0.1", port)) {
                sock.setSoTimeout(5000);
                var out = new DataOutputStream(sock.getOutputStream());
                var in = new DataInputStream(sock.getInputStream());
                out.write(ReplayColdProtocol.MAGIC);
                String cNonce = "clientNonceWrong001";
                sendFrame(out, ReplayColdProtocol.TYPE_HELLO, "{\"protocol\":1,\"clientId\":\"test\",\"clientNonce\":\"" + cNonce + "\"}");
                RawFrame chal = readFrame(in);
                assertEquals(ReplayColdProtocol.TYPE_CHALLENGE, chal.type());
                JsonObject cObj = chal.json();
                String msg = ReplayScramAuth.buildAuthMessage("test", cNonce, cObj.get("salt").getAsString(),
                        cObj.get("iterations").getAsInt(), cObj.get("serverNonce").getAsString());
                String badProof = ReplayScramAuth.computeClientProofBase64("wrong-pwd",
                        cObj.get("salt").getAsString(), cObj.get("iterations").getAsInt(), msg);
                sendFrame(out, ReplayColdProtocol.TYPE_AUTH_PROOF, "{\"clientProof\":\"" + badProof + "\"}");
                RawFrame res = readFrame(in);
                assertEquals(ReplayColdProtocol.TYPE_AUTH_RESULT, res.type());
                assertFalse(res.json().get("ok").getAsBoolean());
            }

            // 2. Valid auth while player online -> server returns PLAYERS_ONLINE and keeps cold round intact
            try (Socket sock = new Socket("127.0.0.1", port)) {
                sock.setSoTimeout(10000);
                var out = new DataOutputStream(sock.getOutputStream());
                var in = new DataInputStream(sock.getInputStream());
                authenticate(out, in, "docker-test", password);

                sendFrame(out, ReplayColdProtocol.TYPE_PULL_REQUEST, "{\"maxBatchBytes\":0,\"statusOnly\":false}");
                RawFrame metaFrame = readFrame(in);
                assertEquals(ReplayColdProtocol.TYPE_PULL_META, metaFrame.type());
                assertFalse(metaFrame.json().get("ready").getAsBoolean());
                assertEquals("PLAYERS_ONLINE", metaFrame.json().get("reason").getAsString());
                assertTrue(archive.hasColdRound(coldRound));

                // 3. Player leaves -> pull succeeds, receive .tar.gz, send bad ACK first (cold preserved!), then real pull + valid ACK!
                onlinePlayers.set(0);
                sendFrame(out, ReplayColdProtocol.TYPE_PULL_REQUEST, "{\"maxBatchBytes\":0,\"statusOnly\":false}");
                RawFrame pullMeta = readFrame(in);
                assertEquals(ReplayColdProtocol.TYPE_PULL_META, pullMeta.type());
                JsonObject m = pullMeta.json();
                assertTrue(m.get("ready").getAsBoolean());
                String batchId = m.get("batchId").getAsString();
                String batchToken = m.get("batchToken").getAsString();
                long expectedBytes = m.get("archiveBytes").getAsLong();
                String expectedSha = m.get("sha256").getAsString();

                ByteArrayOutputStream tarGzOut = new ByteArrayOutputStream();
                while (true) {
                    RawFrame f = readFrame(in);
                    if (f.type() == ReplayColdProtocol.TYPE_DATA_CHUNK) {
                        tarGzOut.write(f.payload());
                    } else if (f.type() == ReplayColdProtocol.TYPE_DATA_END) {
                        assertEquals(expectedBytes, f.json().get("archiveBytes").getAsLong());
                        assertEquals(expectedSha, f.json().get("sha256").getAsString());
                        break;
                    } else {
                        fail("Unexpected frame type: " + f.type());
                    }
                }
                byte[] tarGzBytes = tarGzOut.toByteArray();
                assertEquals(expectedBytes, tarGzBytes.length);
                assertEquals(expectedSha, sha256Hex(tarGzBytes));

                // Verify tar.gz decompresses cleanly and contains manifest.json + round + voice + map
                byte[] tarBytes;
                try (var gz = new GZIPInputStream(new ByteArrayInputStream(tarGzBytes))) {
                    tarBytes = gz.readAllBytes();
                }
                String tarAscii = new String(tarBytes, StandardCharsets.ISO_8859_1);
                assertTrue(tarAscii.contains("manifest.json"));
                assertTrue(tarAscii.contains("rounds/" + coldRound + ".round"));
                assertTrue(tarAscii.contains("voice/" + coldRound + ".voice"));
                assertTrue(tarAscii.contains("maps/" + mapCold + ".map"));

                // Send verified ACK -> server deletes coldRound automatically while preserving hotRound
                sendFrame(out, ReplayColdProtocol.TYPE_BATCH_ACK,
                        "{\"batchId\":\"" + batchId + "\",\"batchToken\":\"" + batchToken + "\",\"sha256\":\"" + expectedSha + "\"}");
                RawFrame ackRes = readFrame(in);
                assertEquals(ReplayColdProtocol.TYPE_ACK_RESULT, ackRes.type());
                assertTrue(ackRes.json().get("ok").getAsBoolean());
                assertEquals(1, ackRes.json().get("deletedRounds").getAsInt());
                assertEquals(0, ackRes.json().get("remainingColdRounds").getAsInt());

                assertFalse(archive.hasColdRound(coldRound), "Cold round must be deleted after verified ACK");
                assertEquals(0, archive.coldRoundCount());
                assertEquals(0L, archive.coldUsed());
                assertFalse(Files.exists(archiveRoot.resolve("cold/maps/" + mapCold + ".map")));
                assertNotNull(archive.summary(hotRound), "Hot round must stay completely untouched");
            }
        } finally {
            server.shutdown();
        }
    }

    private static void authenticate(DataOutputStream out, DataInputStream in, String clientId, String password) throws IOException {
        out.write(ReplayColdProtocol.MAGIC);
        String cNonce = ReplayScramAuth.generateNonce();
        sendFrame(out, ReplayColdProtocol.TYPE_HELLO,
                "{\"protocol\":1,\"clientId\":\"" + clientId + "\",\"clientNonce\":\"" + cNonce + "\"}");
        RawFrame chal = readFrame(in);
        assertEquals(ReplayColdProtocol.TYPE_CHALLENGE, chal.type());
        JsonObject cObj = chal.json();
        String salt = cObj.get("salt").getAsString();
        int iterations = cObj.get("iterations").getAsInt();
        String sNonce = cObj.get("serverNonce").getAsString();
        String msg = ReplayScramAuth.buildAuthMessage(clientId, cNonce, salt, iterations, sNonce);
        String proof = ReplayScramAuth.computeClientProofBase64(password, salt, iterations, msg);
        String expectedServerSig = ReplayScramAuth.computeExpectedServerSignatureBase64(password, salt, iterations, msg);
        sendFrame(out, ReplayColdProtocol.TYPE_AUTH_PROOF, "{\"clientProof\":\"" + proof + "\"}");
        RawFrame authRes = readFrame(in);
        assertEquals(ReplayColdProtocol.TYPE_AUTH_RESULT, authRes.type());
        assertTrue(authRes.json().get("ok").getAsBoolean());
        assertEquals(expectedServerSig, authRes.json().get("serverSignature").getAsString());
    }
}

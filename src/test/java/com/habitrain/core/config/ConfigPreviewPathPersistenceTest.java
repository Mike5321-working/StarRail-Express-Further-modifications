package com.habitrain.core.config;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ConfigPreviewPathPersistenceTest {
    @TempDir Path directory;

    @Test void cleanConfigWithBlankPreviewPersistsUploadAndRefreshesAuthoritativeRevision() throws Exception {
        verifyPersistence("");
    }

    @Test void customPreviewPathIsReplacedWithoutLosingOtherProfileFields() throws Exception {
        verifyPersistence("previews/legacy.png");
    }

    @Test void missingProfileIsCreatedAndPersisted() {
        Path file = directory.resolve("config.json");
        ConfigManager manager = manager(file, null);
        assertEquals(ConfigSaveResult.Status.SAVED, manager.saveMapVotePreviewPath("station", "previews/new.png").status());
        ConfigRepository reloaded = new ConfigRepository();
        new ConfigStore(file.toFile()).load(reloaded);
        assertEquals("previews/new.png", reloaded.getModeMapVote().maps.get("station").profile.previewPath);
    }

    @Test void failedWriteRestoresExistingProfileAndAuthoritativeJson() throws Exception {
        verifyFailedWrite(new MapVoteProfileSettings());
    }

    @Test void failedWriteDoesNotLeaveNewProfileInLiveConfig() throws Exception {
        verifyFailedWrite(null);
    }

    @Test void rejectedStagedUploadAfterConcurrentEditPreservesLivePreviewPathAndBytes() throws Exception {
        Path file = directory.resolve("config.json");
        Path profileDir = directory.resolve("profiles");
        String liveRelPath = "previews/" + com.habitrain.core.vote.MapVoteProfileStore.escapeId("station") + ".png";
        MapVoteProfileSettings initialProfile = new MapVoteProfileSettings();
        initialProfile.description = "original";
        initialProfile.previewPath = liveRelPath;
        ConfigManager manager = manager(file, initialProfile);

        var io = new com.habitrain.core.vote.MapVoteProfileStore.UploadContext(profileDir, true, java.util.Set.of());
        byte[] oldPng = testPng(0xFFFF0000);
        byte[] newPng = testPng(0xFF0000FF);
        assertTrue(com.habitrain.core.vote.MapVoteProfileStore.saveUploadedPreview(io, "station", "", oldPng).success());
        Path liveFile = profileDir.resolve(liveRelPath);
        assertArrayEquals(oldPng, Files.readAllBytes(liveFile));

        // Capture snapshot before staging upload, then stage new PNG on background worker
        MapVoteEntry expectedEntry = manager.getModeMapVoteSettings().maps.get("station");
        MapVoteProfileSettings expectedProfile = expectedEntry.profile;
        var staged = com.habitrain.core.vote.MapVoteProfileStore.stageUploadedPreview(io, "station", newPng);
        assertTrue(staged.success());
        assertNotNull(staged.stagedFile());
        assertTrue(Files.isRegularFile(staged.stagedFile()));
        assertNotEquals(liveRelPath, staged.relativePath());

        // Simulate concurrent admin edit replacing the profile object while keeping the same previewPath
        MapVoteProfileSettings concurrentProfile = new MapVoteProfileSettings();
        concurrentProfile.description = "edited concurrently";
        concurrentProfile.previewPath = liveRelPath;
        expectedEntry.profile = concurrentProfile;

        var commit = com.habitrain.core.network.PreviewUploadService.finalizeStagedUpload(
                manager, io, "station", expectedEntry, expectedProfile, liveRelPath, true, staged);
        assertEquals(com.habitrain.core.network.PreviewUploadService.CommitStatus.UNAUTHORIZED_OR_CHANGED, commit.status());

        // Staged file must be cleaned up, and live path + live PNG bytes + loaded profile MUST still be oldPng!
        assertFalse(Files.exists(staged.stagedFile()), "rejected staged PNG must be deleted");
        assertEquals(liveRelPath, manager.getModeMapVoteSettings().maps.get("station").profile.previewPath);
        assertArrayEquals(oldPng, Files.readAllBytes(liveFile), "live PNG bytes must remain untouched on rejection");
        var loaded = com.habitrain.core.vote.MapVoteProfileStore.loadProfiles(
                profileDir, java.util.List.of("station"), manager.getModeMapVoteSettings().maps);
        assertArrayEquals(oldPng, loaded.get("station").previewBytes());

        // Happy path without concurrent edit: commits new staged file and removes previous unshared file
        var staged2 = com.habitrain.core.vote.MapVoteProfileStore.stageUploadedPreview(io, "station", newPng);
        assertTrue(staged2.success());
        var commit2 = com.habitrain.core.network.PreviewUploadService.finalizeStagedUpload(
                manager, io, "station", expectedEntry, concurrentProfile, liveRelPath, true, staged2);
        assertEquals(com.habitrain.core.network.PreviewUploadService.CommitStatus.COMMITTED, commit2.status());
        assertEquals(staged2.relativePath(), manager.getModeMapVoteSettings().maps.get("station").profile.previewPath);
        var loaded2 = com.habitrain.core.vote.MapVoteProfileStore.loadProfiles(
                profileDir, java.util.List.of("station"), manager.getModeMapVoteSettings().maps);
        assertArrayEquals(newPng, loaded2.get("station").previewBytes());
        com.habitrain.core.vote.MapVoteProfileStore.clearCache();
    }

    private static byte[] testPng(int argb) throws Exception {
        var img = new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, argb);
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private void verifyPersistence(String oldPath) throws Exception {
        Path file = directory.resolve("config.json");
        MapVoteProfileSettings profile = new MapVoteProfileSettings();
        profile.description = "keep this description";
        profile.previewPath = oldPath;
        ConfigManager manager = manager(file, profile);
        assertEquals(ConfigSaveResult.Status.NO_CHANGE, manager.save().status());
        long oldRevision = manager.revision();

        assertEquals(ConfigSaveResult.Status.SAVED, manager.saveMapVotePreviewPath("station", "previews/new.png").status());
        assertTrue(manager.revision() > oldRevision);
        var authoritative = JsonParser.parseString(manager.authoritativeSyncJson()).getAsJsonObject();
        assertEquals("previews/new.png", authoritative.getAsJsonObject("modeMapVote").getAsJsonObject("maps")
                .getAsJsonObject("station").getAsJsonObject("profile").get("preview").getAsString());
        ConfigRepository reloaded = new ConfigRepository();
        new ConfigStore(file.toFile()).load(reloaded);
        assertEquals("previews/new.png", reloaded.getModeMapVote().maps.get("station").profile.previewPath);
        assertEquals("keep this description", reloaded.getModeMapVote().maps.get("station").profile.description);
        String saved = Files.readString(file);
        assertEquals(ConfigSaveResult.Status.NO_CHANGE, manager.saveMapVotePreviewPath("station", "previews/new.png").status());
        assertEquals(saved, Files.readString(file));
    }

    private void verifyFailedWrite(MapVoteProfileSettings original) throws Exception {
        Path file = directory.resolve("config.json");
        if (original != null) original.previewPath = "previews/old.png";
        ConfigManager manager = manager(file, original);
        long revision = manager.revision();
        String authoritative = manager.authoritativeSyncJson();
        Files.delete(file);
        Files.createDirectory(file);
        assertEquals(ConfigSaveResult.Status.FAILED, manager.saveMapVotePreviewPath("station", "previews/new.png").status());
        assertSame(original, manager.getModeMapVoteSettings().maps.get("station").profile);
        if (original != null) assertEquals("previews/old.png", original.previewPath);
        assertEquals(revision, manager.revision());
        assertEquals(authoritative, manager.authoritativeSyncJson());
    }

    private ConfigManager manager(Path file, MapVoteProfileSettings profile) {
        ConfigManager manager = new ConfigManager(new ConfigStore(file.toFile()));
        MapVoteEntry entry = MapVoteEntry.createDefault();
        entry.profile = profile;
        manager.getModeMapVoteSettings().maps.put("station", entry);
        manager.setModeMapVoteSettings(manager.getModeMapVoteSettings());
        assertEquals(ConfigSaveResult.Status.SAVED, manager.save().status());
        return manager;
    }
}

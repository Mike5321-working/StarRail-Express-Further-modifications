package com.habitrain.core.scene.server;

import com.habitrain.core.api.scene.SceneInstanceSpec;
import com.habitrain.core.api.scene.model.SceneInstance;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SceneTransferVisibilityTest {
    @Test void permissionMustStillExistForEveryPrivateAssetRequest() {
        UUID owner = UUID.randomUUID(), other = UUID.randomUUID(); String hash = "a".repeat(64);
        var spec = SceneInstanceSpec.builder("test:private").assetKey("asset").dimension("minecraft:overworld").visibleTo(Set.of(owner)).build();
        var instance = new SceneInstance(spec, hash, 1, -1, -1, 0);
        assertTrue(SceneTransferService.instanceAllows(instance, owner, "minecraft:overworld", hash));
        assertFalse(SceneTransferService.instanceAllows(instance, other, "minecraft:overworld", hash));
        assertFalse(SceneTransferService.instanceAllows(instance, owner, "minecraft:the_nether", hash));
        assertFalse(SceneTransferService.instanceAllows(instance, owner, "minecraft:overworld", "b".repeat(64)));
        var changed = new SceneInstance(spec.toBuilder().visibleTo(Set.of(other)).build(), hash, 2, -1, -1, 0);
        assertFalse(SceneTransferService.instanceAllows(changed, owner, "minecraft:overworld", hash));
        assertFalse(SceneTransferService.instanceAllows(null, owner, "minecraft:overworld", hash));
    }

    @Test void adminPreviewAndStagingGrantsFailImmediatelyOnPermissionRevocationWhilePublicGrantRemains() {
        UUID playerId = UUID.randomUUID();
        String previewHash = "1".repeat(64);
        String stagingHash = "2".repeat(64);
        String publicHash = "3".repeat(64);
        SceneTransferService transfer = SceneTransferService.getInstance();
        transfer.onPlayerDisconnect(playerId);
        try {
            // Admin preview grant requires live admin access (OP2 + MenuGate)
            transfer.authorizeAdminPreview(playerId, previewHash, 1024L);
            var previewAuth = transfer.authorizationForTests(playerId, previewHash);
            assertNotNull(previewAuth);
            assertFalse(previewAuth.publicGrant());
            assertTrue(previewAuth.adminPreviewGrant());
            assertTrue(SceneTransferService.isAuthorizationActive(previewAuth, true, false, false));
            assertFalse(SceneTransferService.isAuthorizationActive(previewAuth, false, false, false));

            // Staging grant requires BOTH live admin access AND active staging session
            var stagingAuth = new SceneTransferService.TransferAuthorization(
                    1024L, new java.io.File("staged.hscene"), "staging-1", null, false, false, null);
            assertTrue(SceneTransferService.isAuthorizationActive(stagingAuth, true, true, false));
            assertFalse(SceneTransferService.isAuthorizationActive(stagingAuth, false, true, false));
            assertFalse(SceneTransferService.isAuthorizationActive(stagingAuth, true, false, false));

            // Public gameplay grant stays active even without admin access, and admin preview does not overwrite it
            transfer.authorize(playerId, publicHash, 2048L);
            transfer.authorizeAdminPreview(playerId, publicHash, 2048L);
            var mergedPublicAuth = transfer.authorizationForTests(playerId, publicHash);
            assertNotNull(mergedPublicAuth);
            assertTrue(mergedPublicAuth.publicGrant());
            assertTrue(mergedPublicAuth.adminPreviewGrant());
            assertTrue(SceneTransferService.isAuthorizationActive(mergedPublicAuth, false, false, false));
        } finally {
            transfer.onPlayerDisconnect(playerId);
        }
    }
}

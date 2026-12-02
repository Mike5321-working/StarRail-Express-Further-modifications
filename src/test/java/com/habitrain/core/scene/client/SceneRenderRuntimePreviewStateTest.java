package com.habitrain.core.scene.client;

import com.habitrain.core.api.scene.asset.SceneAssetDescriptor;
import com.habitrain.core.api.scene.model.SceneProfile;
import com.habitrain.core.api.scene.model.SceneRotation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SceneRenderRuntimePreviewStateTest {
    private final SceneRenderRuntime runtime = SceneRenderRuntime.getInstance();

    @AfterEach
    void resetRuntime() {
        runtime.reset();
    }

    @Test
    void lateMatchFinishRetainsAlreadyReceivedLobbyState() {
        String lobby = com.habitrain.core.api.scene.SceneMotionSettings.LOBBY_MAP_KEY;
        SceneProfile profile = com.habitrain.core.api.scene.SceneMotionSettings.createDefault().getProfile(lobby);
        // A preview suppresses graphics/effect setup while the server state arrives.
        runtime.startPreview("old_match", profile, SceneAssetDescriptor.EMPTY);
        var state = new com.habitrain.core.api.scene.model.SceneRuntimeState(true, 100, 2, lobby, "", profile);
        runtime.updateRuntimeState(state);

        SceneClientRuntime.onMatchFinished();

        assertFalse(runtime.isPreviewActive());
        assertEquals(state, runtime.getCurrentState());
        assertTrue(runtime.getCurrentState().isActive());
    }

    @Test
    void previewStateIsOwnedByRuntimeAndScopedToItsMap() {
        runtime.startPreview("wathe", new SceneProfile(), SceneAssetDescriptor.EMPTY);

        assertTrue(runtime.isPreviewActive());
        assertTrue(runtime.isPreviewActiveFor("wathe"));
        assertFalse(runtime.isPreviewActiveFor("another_map"));

        runtime.updatePreviewProfile("wathe", new SceneProfile());
        assertTrue(runtime.isPreviewActiveFor("wathe"));

        runtime.stopPreview();
        assertFalse(runtime.isPreviewActive());
        assertFalse(runtime.isPreviewActiveFor("wathe"));
    }

    @Test
    void sceneModelTransformIsComposedWithTheCameraViewMatrix() {
        Matrix4f view = new Matrix4f().rotationY(0.75f);
        Matrix4f model = new Matrix4f().translation(2.0f, 3.0f, 0.0f);

        Vector3f expected = view.transformPosition(new Vector3f(2.0f, 3.0f, 0.0f));
        Vector3f actual = SceneRenderRuntime.composeModelView(view, model)
                .transformPosition(new Vector3f());

        assertEquals(expected.x, actual.x, 0.0001f);
        assertEquals(expected.y, actual.y, 0.0001f);
        assertEquals(expected.z, actual.z, 0.0001f);
    }

    @Test
    void fixedRotationIsAppliedAroundTheConfiguredLocalPivot() {
        Matrix4f model = SceneRenderRuntime.buildSceneModelMatrix(
                10.0, 0.0, 20.0,
                new double[]{1.0, 0.0, 1.0},
                new SceneRotation(90.0, 0.0, 0.0),
                null, 0.0, false);

        Vector3f pivot = model.transformPosition(new Vector3f(1.0f, 0.0f, 1.0f));
        assertEquals(11.0f, pivot.x, 0.0001f);
        assertEquals(0.0f, pivot.y, 0.0001f);
        assertEquals(21.0f, pivot.z, 0.0001f);

        Vector3f rotated = model.transformPosition(new Vector3f(2.0f, 0.0f, 1.0f));
        assertEquals(11.0f, rotated.x, 0.0001f);
        assertEquals(0.0f, rotated.y, 0.0001f);
        assertEquals(20.0f, rotated.z, 0.0001f);
    }

    private static SceneMeshSet dummyMeshSet() {
        SceneMeshSet mesh = new SceneMeshSet();
        mesh.addBatch(new SceneMeshSet.Batch(new SceneMeshSet(), 0, 0, 0, 1, 1, 1));
        return mesh;
    }

    private static SceneAssetDescriptor descriptor(String hashChar) {
        return new SceneAssetDescriptor(hashChar.repeat(64), 1024L, 256L, 1, 1, "fp", 1L);
    }

    @Test
    void resourceReloadDuringTransitionFromAToBRebuildsBAndRejectsStaleACallback() {
        String hashA = "a".repeat(64);
        String hashB = "b".repeat(64);
        SceneAssetDescriptor descA = descriptor("a");
        SceneAssetDescriptor descB = descriptor("b");

        java.util.List<String> launched = new java.util.ArrayList<>();
        java.util.Map<String, java.util.ArrayDeque<java.util.concurrent.CompletableFuture<SceneMeshBuilder.MeshBuildResult>>> futuresByHash =
                new java.util.HashMap<>();
        runtime.setPrimaryBuildLauncherForTest(desc -> {
            launched.add(desc.sha256());
            var future = new java.util.concurrent.CompletableFuture<SceneMeshBuilder.MeshBuildResult>();
            futuresByHash.computeIfAbsent(desc.sha256(), k -> new java.util.ArrayDeque<>()).addLast(future);
            return future;
        });

        // 1) Register manifests for A and B, activate A and finish building A
        runtime.acceptManifest("map_a", descA);
        runtime.acceptManifest("map_b", descB);
        SceneProfile profile = new SceneProfile();
        profile.setEnabled(true);
        runtime.updateRuntimeState(new com.habitrain.core.api.scene.model.SceneRuntimeState(
                true, 100L, 1, "map_a", hashA, profile));
        assertEquals(java.util.List.of(hashA), launched);
        futuresByHash.get(hashA).pollFirst().complete(new SceneMeshBuilder.MeshBuildResult(dummyMeshSet(), null));
        assertEquals(hashA, runtime.getLoadedAssetHashForTest());
        assertTrue(runtime.isRuntimeMeshReady());

        // 2) Transition runtime from A -> B: A is still loadedAssetHash, B is preparing
        runtime.updateRuntimeState(new com.habitrain.core.api.scene.model.SceneRuntimeState(
                true, 120L, 2, "map_b", hashB, profile));
        assertEquals(hashA, runtime.getLoadedAssetHashForTest());
        assertTrue(runtime.getPreparingHashesForTest().contains(hashB));
        var staleBFuture = futuresByHash.get(hashB).pollFirst();
        assertNotNull(staleBFuture);

        // 3) Resource reload fires mid-transition: MUST choose B (not stale A!) to rebuild
        launched.clear();
        runtime.onResourceReload();
        assertEquals(java.util.List.of(hashB), launched,
                "Resource reload during A -> B transition must rebuild desired B, not stale A");
        assertTrue(staleBFuture.isCancelled());

        // 4) Even if a stale pre-reload completion tried to finish for A/B, it cannot activate
        SceneMeshSet staleMesh = dummyMeshSet();
        staleBFuture.complete(new SceneMeshBuilder.MeshBuildResult(staleMesh, null));
        assertEquals("", runtime.getLoadedAssetHashForTest());

        // 5) Post-reload B build completes -> automatically activates B!
        var freshBFuture = futuresByHash.get(hashB).pollFirst();
        assertNotNull(freshBFuture);
        freshBFuture.complete(new SceneMeshBuilder.MeshBuildResult(dummyMeshSet(), null));
        assertEquals(hashB, runtime.getLoadedAssetHashForTest());
        assertTrue(runtime.isRuntimeMeshReady());
    }

    @Test
    void previewTransitionReloadSelectsPreviewTargetOverStaleLoadedHash() {
        String hashA = "a".repeat(64);
        String hashB = "b".repeat(64);
        assertEquals(hashB, SceneRenderRuntime.selectPrimaryReloadHash(
                true, hashB, false, "", java.util.Set.of(), hashB, "", hashA));
        assertEquals(hashB, SceneRenderRuntime.selectPrimaryReloadHash(
                false, "", true, hashB, java.util.Set.of(), hashB, "", hashA));
    }
}

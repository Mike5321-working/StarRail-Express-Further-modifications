package com.habitrain.core.role.extension;

import com.habitrain.core.api.WinResult;
import com.habitrain.core.api.role.v2.CompiledModifyOverlay;
import com.habitrain.core.api.role.v2.EffectiveRole;
import com.habitrain.core.api.role.v2.EffectiveRoleProfile;
import com.habitrain.core.api.role.v2.RoleKey;
import com.habitrain.core.api.role.v2.RoleSnapshot;
import com.habitrain.core.api.role.v2.RoleSnapshotId;
import com.habitrain.core.api.role.v2.definition.PatchPriority;
import com.habitrain.core.api.role.v2.definition.RolePatch;
import com.habitrain.core.api.role.v2.behavior.RoleWinCheckContext;
import io.wifi.starrailexpress.api.NormalRole;
import io.wifi.starrailexpress.api.SRERole;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for Batch 5 role extension fixes:
 * - #27: KEEP_CANONICAL_ID replacement evaluates MODIFY win hook via active snapshot/effective role.
 * - #29: Removing compiled relations clears runtime relations & counterpart reverse links and restores cleanly.
 * - #30: Early functional patches (colorProvider/flagsPatch/spawnInfoPatch) do not override later scalar patches.
 */
class RoleOverlayAndWinRegressionTest {

    @BeforeEach
    void setUp() {
        RoleRuntimeOverlayApplier.clear();
    }

    @AfterEach
    void tearDown() {
        RoleRuntimeOverlayApplier.clear();
    }

    private static NormalRole makeRole(String id, int color, boolean innocent, boolean canUseKiller) {
        return new NormalRole(
                ResourceLocation.parse(id),
                color,
                innocent,
                canUseKiller,
                SRERole.MoodType.REAL,
                Integer.MAX_VALUE,
                false
        );
    }

    // ------------------------------------------------------------------
    // #27: KEEP_CANONICAL_ID replacement + MODIFY win hook
    // ------------------------------------------------------------------
    @Test
    void keepCanonicalIdReplacementEvaluatesModifyWinHookBeforeUnoverlaidBaseRole() {
        ResourceLocation canonicalId = ResourceLocation.parse("sre:vigilante");
        UUID winner = UUID.fromString("00000000-0000-0000-0000-000000000027");

        // Upstream original role has NO overlay (e.g. sitting in TMMRoles.ROLES)
        NormalRole original = makeRole("sre:vigilante", 0xFF112233, true, false);
        // KEEP_CANONICAL_ID replacement shares the same canonical ID and carries the MODIFY overlay
        NormalRole replacement = makeRole("sre:vigilante", 0xFF445566, true, false);

        RolePatch winPatch = RolePatch.builder(canonicalId)
                .winConditionHook(ctx -> new WinResult(List.of(winner), "replacement win"))
                .build();
        CompiledModifyOverlay overlay = RoleExtensionCompiler.compileModifyOverlay(replacement, List.of(winPatch), null);
        RoleRuntimeOverlayApplier.applyModifiesAndReturn(replacement, List.of(winPatch));

        // Candidate list puts snapshot effective replacement first and un-overlaid original as fallback
        List<RoleV2WinHookSupport.CandidateRole> candidates = List.of(
                new RoleV2WinHookSupport.CandidateRole(replacement, overlay),
                new RoleV2WinHookSupport.CandidateRole(original, null)
        );

        RoleV2WinHookSupport.V2WinCheck hit = RoleV2WinHookSupport.evaluateCandidates(
                candidates,
                canonicalId::equals,
                role -> new RoleWinCheckContext(null, role, true, false)
        );
        assertNotNull(hit, "KEEP_CANONICAL_ID replacement must trigger its MODIFY win hook");
        assertSame(replacement, hit.role());
        assertEquals(List.of(winner), hit.result().getWinners());
        assertEquals("replacement win", hit.result().getReason());
    }

    // ------------------------------------------------------------------
    // #29: Removing relations clears runtime links + counterpart reverse links
    // ------------------------------------------------------------------
    @Test
    void removingCompiledRelationsClearsRuntimeRelationsAndCounterpartReverseLinksAndRestoresCleanly() {
        ResourceLocation baseId = ResourceLocation.parse("test:base_rel");
        ResourceLocation rivalId = ResourceLocation.parse("test:rival_rel");
        ResourceLocation allyId = ResourceLocation.parse("test:ally_rel");
        ResourceLocation occId = ResourceLocation.parse("test:occ_rel");

        NormalRole base = makeRole("test:base_rel", 0xFF111111, true, false);
        NormalRole rival = makeRole("test:rival_rel", 0xFF222222, false, true);
        NormalRole ally = makeRole("test:ally_rel", 0xFF333333, true, false);
        NormalRole occ = makeRole("test:occ_rel", 0xFF444444, true, false);

        // Baseline bidirectional opposing + occupation + related links
        base.opposingRoles.add(rival);
        rival.opposingRoles.add(base);
        base.occupationRoles.add(occ);
        base.relatedRoles.add(ally);

        Map<ResourceLocation, SRERole> lookup = Map.of(
                baseId, base,
                rivalId, rival,
                allyId, ally,
                occId, occ
        );
        RoleRuntimeOverlayApplier.setRelationResolver(key -> lookup.get(key.location()));

        RolePatch removeAllRelations = RolePatch.builder(baseId)
                .opposing(RolePatch.RoleKeyListPatch.remove(RoleKey.of(rivalId)))
                .occupation(RolePatch.RoleKeyListPatch.remove(RoleKey.of(occId)))
                .related(RolePatch.RoleKeyListPatch.remove(RoleKey.of(allyId)))
                .build();

        CompiledModifyOverlay overlay = RoleExtensionCompiler.compileModifyOverlay(base, List.of(removeAllRelations), null);
        assertTrue(overlay.opposingKeys().isEmpty());
        assertTrue(overlay.occupationKeys().isEmpty());
        assertTrue(overlay.relatedKeys().isEmpty());

        EffectiveRole eff = new EffectiveRole(
                EffectiveRoleProfile.from(RoleKey.of(baseId), base, EffectiveRole.Source.MODIFIED),
                base,
                overlay
        );
        RoleSnapshot snapshot = new RoleSnapshot(
                new RoleSnapshotId(1L),
                Map.of(baseId, eff),
                Map.of(),
                Set.of()
        );

        RoleRuntimeOverlayApplier.activate(snapshot);

        assertFalse(base.opposingRoles.contains(rival), "Removed opposing role must be cleared from base");
        assertFalse(rival.opposingRoles.contains(base), "Counterpart reverse opposing link must be unlinked");
        assertFalse(base.occupationRoles.contains(occ), "Removed occupation role must be cleared from base");
        assertFalse(base.relatedRoles.contains(ally), "Removed related role must be cleared from base");

        // Restoring baselines brings both ends back to pristine state
        RoleRuntimeOverlayApplier.restoreAll();
        assertTrue(base.opposingRoles.contains(rival), "Baseline opposing role must be restored");
        assertTrue(rival.opposingRoles.contains(base), "Counterpart reverse opposing link must be restored");
        assertTrue(base.occupationRoles.contains(occ), "Baseline occupation role must be restored");
        assertTrue(base.relatedRoles.contains(ally), "Baseline related role must be restored");
    }

    // ------------------------------------------------------------------
    // #30: Early functional patches must NOT override later scalar patches
    // ------------------------------------------------------------------
    @Test
    void earlierFunctionalPatchDoesNotOverrideLaterScalarPatchWhenApplied() {
        ResourceLocation id = ResourceLocation.parse("test:priority_role");
        NormalRole role = makeRole("test:priority_role", 0xFF000000, false, false);
        role.setDefaultMax(1);

        RolePatch earlyFunctional = RolePatch.builder(id)
                .priority(PatchPriority.EARLY)
                .colorProvider((orig, server) -> 0xFF111111)
                .flagsPatch((orig, server, out) -> out.isInnocent = true)
                .spawnInfoPatch((orig, server, out) -> out.defaultMax = 9)
                .build();

        RolePatch lateScalar = RolePatch.builder(id)
                .priority(PatchPriority.LATE)
                .color(0xFF998877)
                .innocent(RolePatch.BooleanPatch.set(false))
                .defaultMax(RolePatch.IntPatch.set(3))
                .build();

        CompiledModifyOverlay compiled = RoleExtensionCompiler.compileModifyOverlay(
                role, List.of(earlyFunctional, lateScalar), null);
        assertEquals(0xFF998877, compiled.color());
        assertFalse(compiled.innocent());
        assertEquals(3, compiled.defaultMax());

        RoleRuntimeOverlayApplier.applyModifiesAndReturn(role, List.of(earlyFunctional, lateScalar));

        assertEquals(0xFF998877, role.color(), "Late scalar color must win over early colorProvider");
        assertFalse(role.isInnocent(), "Late scalar innocent flag must win over early flagsPatch");
        assertEquals(3, role.defaultMaxCount, "Late scalar defaultMax must win over early spawnInfoPatch");
    }
}

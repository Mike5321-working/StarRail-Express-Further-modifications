package com.habitrain.core.role.extension;

import com.habitrain.core.api.WinResult;
import com.habitrain.core.api.role.v2.behavior.WinPatch;
import com.habitrain.core.api.role.v2.behavior.RoleWinCheckContext;
import com.habitrain.core.api.role.v2.CompiledModifyOverlay;
import com.habitrain.core.HabiTrainCore;
import com.habitrain.core.api.role.v2.RoleSnapshot;
import com.habitrain.core.role.snapshot.RoleSnapshotManager;
import io.wifi.starrailexpress.api.SRERole;
import io.wifi.starrailexpress.api.TMMRoles;
import io.wifi.starrailexpress.cca.SRERoleWorldComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Bridge for v2 {@code RolePatch#winConditionHook()} as overlay input to
 * {@link com.habitrain.core.role.behavior.RoleEventDispatcher#foldWin}.
 * The v2 MODIFY overlay is applied onto the original role object; this
 * support scans currently overlaid roles and evaluates their declarative
 * win hook. It is not a second Fabric {@code AllowGameEnd} listener.
 */
public final class RoleV2WinHookSupport {

    private RoleV2WinHookSupport() {}

    /**
     * Returns the first non-null {@link WinResult} produced by an active v2
     * MODIFY win hook, or {@code null} when no v2 hook hijacks the game.
     */
    public static @Nullable WinResult check(ServerLevel level) {
        V2WinCheck found = checkWithRole(level);
        return found == null ? null : found.result();
    }

    /** Converts an active declarative v2 hook result into the shared victory fold input. */
    public static WinPatch evaluateAsPatch(@Nullable ServerLevel level) {
        V2WinCheck hit = checkWithRole(level);
        if (hit == null) return WinPatch.noChange();
        return WinPatch.declareCustom(hit.role().identifier().toString(),
                hit.result().getWinners(), hit.result().getReason());
    }

    /** Like {@link #check}, but also returns the role that produced the result. */
    public static @Nullable V2WinCheck checkWithRole(ServerLevel level) {
        if (level == null) {
            return null;
        }
        try {
            java.util.List<CandidateRole> candidates = collectCandidates(level);
            return evaluateCandidates(candidates, id -> hasAssignedRole(level, id),
                    role -> new RoleWinCheckContext(level, role, true, false));
        } catch (Throwable t) {
            HabiTrainCore.LOGGER.warn("[RoleV2WinHookSupport] v2 win hook evaluation failed", t);
        }
        return null;
    }

    record CandidateRole(SRERole role, @Nullable CompiledModifyOverlay overlay) {}

    /**
     * Evaluates win hooks against resolved effective role candidates (preferring the active round
     * snapshot / assigned replaced roles over raw {@link TMMRoles#ROLES}, so KEEP_CANONICAL_ID
     * replacements never miss MODIFY win hooks).
     */
    static @Nullable V2WinCheck evaluateCandidates(
            java.util.Collection<CandidateRole> candidates,
            java.util.function.Predicate<ResourceLocation> isAssigned,
            java.util.function.Function<SRERole, RoleWinCheckContext> ctxFactory) {
        if (candidates == null || candidates.isEmpty()) return null;
        java.util.Set<ResourceLocation> evaluatedIds = new java.util.HashSet<>();
        for (CandidateRole candidate : candidates) {
            if (candidate == null || candidate.role() == null || candidate.role().identifier() == null) {
                continue;
            }
            SRERole role = candidate.role();
            ResourceLocation id = role.identifier();
            if (!evaluatedIds.add(id)) {
                continue;
            }
            CompiledModifyOverlay overlay = candidate.overlay() != null
                    ? candidate.overlay()
                    : RoleOverlayAccessor.currentOverlay(role);
            if (overlay == null || overlay.winConditionHook() == null) {
                continue;
            }
            if (!isAssigned.test(id)) {
                continue;
            }
            RoleWinCheckContext ctx = ctxFactory.apply(role);
            WinResult result = overlay.winConditionHook().check(ctx);
            if (result != null) {
                return new V2WinCheck(role, result);
            }
        }
        return null;
    }

    private static java.util.List<CandidateRole> collectCandidates(ServerLevel level) {
        java.util.List<CandidateRole> out = new java.util.ArrayList<>();
        // 1) Active round snapshot (or lobby snapshot if round snapshot isn't pinned) holds the
        //    effective replacement SRERole + its CompiledModifyOverlay even when KEEP_CANONICAL_ID is used.
        RoleSnapshot snapshot = RoleSnapshotManager.INSTANCE.round();
        if (snapshot == null) {
            snapshot = RoleSnapshotManager.INSTANCE.lobby();
        }
        if (snapshot != null) {
            for (var er : snapshot.effectiveRoles()) {
                if (er != null && er.role() != null && er.role().identifier() != null) {
                    out.add(new CandidateRole(er.role(), er.modifyOverlay()));
                }
            }
        }
        // 2) Actual assigned SRERole instances on this level (covers direct test/runtime assignments).
        try {
            SRERoleWorldComponent roles = SRERoleWorldComponent.KEY.get(level);
            if (roles != null && roles.getRoles() != null) {
                for (SRERole assigned : roles.getRoles().values()) {
                    if (assigned != null && assigned.identifier() != null) {
                        out.add(new CandidateRole(assigned, RoleOverlayAccessor.currentOverlay(assigned)));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // 3) Fallback to TMMRoles registry for any overlaid base role not present in the snapshot.
        for (SRERole role : TMMRoles.ROLES.values()) {
            if (role != null && role.identifier() != null) {
                out.add(new CandidateRole(role, RoleOverlayAccessor.currentOverlay(role)));
            }
        }
        return out;
    }

    /** A v2 win-hook hit: the evaluated role and its result. */
    public record V2WinCheck(SRERole role, WinResult result) {}

    private static boolean hasAssignedRole(ServerLevel level, ResourceLocation targetId) {
        if (level == null || targetId == null) {
            return false;
        }
        try {
            SRERoleWorldComponent roles = SRERoleWorldComponent.KEY.get(level);
            if (roles == null) {
                return false;
            }
            for (SRERole assigned : roles.getRoles().values()) {
                if (assigned != null && targetId.equals(assigned.identifier())) {
                    return true;
                }
            }
        } catch (Throwable throwable) {
            HabiTrainCore.LOGGER.debug(
                    "[RoleV2WinHookSupport] assigned-role check failed for {}", targetId, throwable);
        }
        return false;
    }
}

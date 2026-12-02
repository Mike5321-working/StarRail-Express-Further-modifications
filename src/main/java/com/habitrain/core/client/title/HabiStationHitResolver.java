package com.habitrain.core.client.title;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Pure, MC-free hit resolver for the Station 01 title menu &amp; inline Multiplayer/Singleplayer panels.
 *
 * <p>Each hit box carries the exact rendered target (item identity + list version, or explicit
 * bottom "Edit" fallback marker) captured during rendering. When clicking after an asynchronous
 * list refresh:
 * <ul>
 *     <li>Clicking an {@link EditFallback} row ALWAYS resolves to {@link EditFallback}, even if
 *     newly arrived server/world rows shifted indices past its old position.</li>
 *     <li>Clicking a {@link ServerItem} or {@link WorldItem} resolves to the bound target ONLY if
 *     the list version is unchanged OR that exact target identity still exists in the live snapshot;
 *     deleted or replaced rows are safely rejected instead of joining a different row.</li>
 * </ul>
 */
public final class HabiStationHitResolver {
    private HabiStationHitResolver() {}

    public record Bounds(double x, double y, double w, double h) {
        public boolean contains(double px, double py) {
            return px >= x && px <= x + w && py >= y && py <= y + h;
        }
    }

    public sealed interface Target permits MainItem, ServerItem, WorldItem, EditFallback {
        int renderedIndex();
    }

    public record MainItem(int renderedIndex, Object payload) implements Target {}

    public record ServerItem(int renderedIndex, String identityKey, Object payload, long listVersion) implements Target {}

    public record WorldItem(int renderedIndex, String identityKey, Object payload, long listVersion) implements Target {}

    public record EditFallback(boolean multiplayer, int renderedIndex, long listVersion) implements Target {}

    public record Hit(Bounds bounds, Target target) {}

    public record ResolvedClick(Target target, int liveIndex) {}

    public static String serverIdentity(boolean isLan, @Nullable String address, @Nullable String displayName) {
        return (isLan ? "lan|" : "saved|")
                + (address == null ? "" : address) + "|"
                + (displayName == null ? "" : displayName);
    }

    public static String worldIdentity(@Nullable String levelId) {
        return "world|" + (levelId == null ? "" : levelId);
    }

    /**
     * Resolves a click at virtual coordinates {@code (vx, vy)} against the rendered hits from the
     * last frame and the current live snapshot.
     *
     * @param vx                 virtual X
     * @param vy                 virtual Y
     * @param renderedHits       hits captured during the last render frame for the active panel
     * @param liveIdentities     ordered identity keys in the current live snapshot (empty for MAIN)
     * @param liveListVersion    current live snapshot version (ignored for MAIN)
     * @param liveMainEntryCount current live MAIN entry count (used when resolving {@link MainItem})
     * @return resolved target and its current live index, or {@code null} if nothing matched or
     *         the rendered target was removed/replaced after an async refresh
     */
    public static @Nullable ResolvedClick resolveClick(double vx, double vy,
                                                       List<Hit> renderedHits,
                                                       List<String> liveIdentities,
                                                       long liveListVersion,
                                                       int liveMainEntryCount) {
        if (renderedHits == null || renderedHits.isEmpty()) {
            return null;
        }
        for (Hit hit : renderedHits) {
            if (hit == null || hit.bounds() == null || !hit.bounds().contains(vx, vy)) {
                continue;
            }
            Target target = hit.target();
            if (target instanceof MainItem main) {
                if (main.renderedIndex() < 0 || main.renderedIndex() >= liveMainEntryCount) {
                    return null;
                }
                return new ResolvedClick(main, main.renderedIndex());
            }
            if (target instanceof EditFallback edit) {
                // Bottom "Edit" card always opens the native editor, never a newly shifted data row.
                int editLiveIndex = liveIdentities != null ? liveIdentities.size() : edit.renderedIndex();
                return new ResolvedClick(edit, editLiveIndex);
            }
            if (target instanceof ServerItem server) {
                return resolveDataTarget(server, server.identityKey(), server.listVersion(),
                        liveIdentities, liveListVersion);
            }
            if (target instanceof WorldItem world) {
                return resolveDataTarget(world, world.identityKey(), world.listVersion(),
                        liveIdentities, liveListVersion);
            }
        }
        return null;
    }

    private static @Nullable ResolvedClick resolveDataTarget(Target target,
                                                             String identityKey,
                                                             long renderedVersion,
                                                             List<String> liveIdentities,
                                                             long liveVersion) {
        if (liveIdentities == null || liveIdentities.isEmpty()) {
            return null;
        }
        if (renderedVersion == liveVersion) {
            int idx = target.renderedIndex();
            if (idx >= 0 && idx < liveIdentities.size() && Objects.equals(liveIdentities.get(idx), identityKey)) {
                return new ResolvedClick(target, idx);
            }
        }
        // List changed asynchronously between render and click: only proceed if the EXACT visible
        // target still exists in the live snapshot; deleted or replaced rows are safely rejected.
        for (int i = 0; i < liveIdentities.size(); i++) {
            if (Objects.equals(liveIdentities.get(i), identityKey)) {
                return new ResolvedClick(target, i);
            }
        }
        return null;
    }
}

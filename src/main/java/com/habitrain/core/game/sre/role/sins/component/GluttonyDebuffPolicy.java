package com.habitrain.core.game.sre.role.sins.component;

import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * Pure, CCA-free debuff classification policy for Gluttony.
 *
 * <p>Shared by both pre-application interception ({@code VirtueEffectImmunityMixin}) and
 * periodic server-tick scrubbing ({@code GluttonyComponent#scrubDebuffs}) so both stages
 * enforce the exact same contract for ordinary debuffs, hard-control slowness, and denied
 * mod/custom effects.
 */
public final class GluttonyDebuffPolicy {
    /** Hard root/stun control threshold (e.g., Mime Killer freeze uses Slowness 255). */
    public static final int HARD_CONTROL_SLOWNESS_AMPLIFIER = 100;

    public static final List<String> NEVER_CLEAR_PATH_FRAGMENTS = List.of(
            "betel",
            "psycho",
            "curse",
            "filter",
            "addiction",
            "withdrawal",
            "habitrain",
            "noelles",
            "starrail",
            "sre",
            "custom"
    );

    private GluttonyDebuffPolicy() {}

    public static boolean isDenied(@Nullable ResourceLocation id) {
        if (id == null) return false;
        String path = id.getPath().toLowerCase(Locale.ROOT);
        String full = id.toString().toLowerCase(Locale.ROOT);
        for (String frag : NEVER_CLEAR_PATH_FRAGMENTS) {
            if (path.contains(frag) || full.contains(frag)) return true;
        }
        return false;
    }

    /**
     * Returns {@code true} when Gluttony should block or scrub this effect instance.
     */
    public static boolean shouldImmunityBlockOrScrub(
            boolean clearableVanilla,
            boolean isSlowness,
            int amplifier,
            @Nullable ResourceLocation effectId
    ) {
        if (!clearableVanilla) return false;
        if (isDenied(effectId)) return false;
        if (isSlowness && amplifier >= HARD_CONTROL_SLOWNESS_AMPLIFIER) return false;
        return true;
    }
}

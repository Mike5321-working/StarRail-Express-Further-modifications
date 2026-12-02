package com.habitrain.core.game.sre.role.sins.component;

import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #35: Gluttony's pre-application immunity and per-tick scrub
 * share one policy that blocks ordinary debuffs (including normal slowness) while
 * preserving hard-control slowness (amplifier >= 100, e.g. Mime Killer 255) and denied/custom effects.
 */
class GluttonyDebuffPolicyTest {

    private static final ResourceLocation SLOWNESS_ID = ResourceLocation.parse("minecraft:slowness");
    private static final ResourceLocation POISON_ID = ResourceLocation.parse("minecraft:poison");

    @Test
    void ordinarySlownessIsBlockedAndScrubbedWhileHardControlSlownessIsPreserved() {
        assertTrue(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, true, 0, SLOWNESS_ID));
        assertTrue(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, true, 4, SLOWNESS_ID));
        assertTrue(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, true, 99, SLOWNESS_ID));

        assertFalse(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, true, 100, SLOWNESS_ID),
                "Hard-control slowness at threshold 100 must be preserved");
        assertFalse(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, true, 127, SLOWNESS_ID),
                "Hard-control slowness 127 must be preserved");
        assertFalse(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, true, 255, SLOWNESS_ID),
                "Mime Killer freeze slowness 255 must be preserved");
    }

    @Test
    void ordinaryDebuffsAreBlockedWhileDeniedAndNonClearableEffectsArePreserved() {
        assertTrue(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, false, 0, POISON_ID));
        assertTrue(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, false, 255, POISON_ID));

        assertFalse(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(false, false, 0,
                ResourceLocation.parse("minecraft:glowing")));
        assertFalse(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, false, 0,
                ResourceLocation.parse("habitrain_core:betel_addiction")));
        assertFalse(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, false, 0,
                ResourceLocation.parse("starrailexpress:psycho_filter")));
        assertFalse(GluttonyDebuffPolicy.shouldImmunityBlockOrScrub(true, false, 0,
                ResourceLocation.parse("noellesroles:custom_curse")));
    }
}

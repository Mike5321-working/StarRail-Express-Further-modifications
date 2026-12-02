package com.habitrain.core.scene.client.replay;

import com.habitrain.core.api.match.MatchWinFaction;
import com.habitrain.core.api.match.MatchWinKind;
import com.habitrain.core.api.match.replay.LastMatchReplay;
import com.habitrain.core.api.match.replay.ReplayGameSoundData;
import com.habitrain.core.api.match.replay.ReplaySkillEvent;
import com.habitrain.core.api.match.replay.ReplayTimeline;
import com.habitrain.core.api.scene.model.SceneBounds;
import com.habitrain.core.scene.replay.ReplayCinemaDirector;
import com.habitrain.core.scene.replay.ReplayExportContentOptions;
import com.habitrain.core.scene.replay.ReplayExportContentOptions.ExportMode;
import com.habitrain.core.scene.replay.ReplayExportContentOptions.IdentityReveal;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #23: when IdentityReveal.HIDDEN ("selected player only") is enabled,
 * skill toasts and ending screens (Victory, MVP, Outro leaderboard) in BOTH Classic and Kinetic
 * styles must hide non-focus players' roles and colors — including when focusPlayer is null.
 */
class ReplayExportIdentityMaskingTest {

    private static LastMatchReplay sampleReplay(UUID focusId, UUID otherId) {
        var p1 = new LastMatchReplay.Participant(
                focusId, "Alice", "sre:detective", 0xFF38BDF8, "sre:detective", 0xFF38BDF8,
                MatchWinFaction.PASSENGER, true, 120, 1, 200, 1,
                List.of(new LastMatchReplay.Sample(0, LastMatchReplay.Position.quantize(1, 0, 1), (byte) 0, LastMatchReplay.ALIVE),
                        new LastMatchReplay.Sample(120, LastMatchReplay.Position.quantize(2, 0, 2), (byte) 0, LastMatchReplay.ALIVE)));
        var p2 = new LastMatchReplay.Participant(
                otherId, "Bob", "sre:killer", 0xFFEF4444, "sre:killer", 0xFFEF4444,
                MatchWinFaction.KILLER, true, 120, 3, 500, 2,
                List.of(new LastMatchReplay.Sample(0, LastMatchReplay.Position.quantize(4, 0, 4), (byte) 0, LastMatchReplay.ALIVE),
                        new LastMatchReplay.Sample(120, LastMatchReplay.Position.quantize(5, 0, 5), (byte) 0, LastMatchReplay.ALIVE)));

        ReplaySkillEvent focusSkill = new ReplaySkillEvent(
                1, 40,
                "thirdparty:focus_radar", "Focus Radar", ReplaySkillEvent.CAT_ROLE_SKILL,
                focusId, otherId,
                "sre:detective", 0xFF38BDF8,
                LastMatchReplay.Position.quantize(1, 0, 1), LastMatchReplay.Position.quantize(4, 0, 4),
                40, "", true);
        ReplaySkillEvent otherSkill = new ReplaySkillEvent(
                2, 42,
                "thirdparty:shadow_cloak", "Shadow Cloak", ReplaySkillEvent.CAT_ROLE_SKILL,
                otherId, focusId,
                "sre:killer", 0xFFEF4444,
                LastMatchReplay.Position.quantize(4, 0, 4), LastMatchReplay.Position.quantize(1, 0, 1),
                40, "", true);

        return new LastMatchReplay(
                UUID.randomUUID(),
                0L,
                120,
                "train",
                "murder",
                "KILLERS",
                MatchWinKind.KILLER,
                "", "", "", 0xFFEF4444,
                new SceneBounds(0, 0, 0, 16, 16, 16),
                null,
                List.of(p1, p2),
                List.of(),
                List.of(),
                otherId, // MVP is the non-focus player!
                3,
                false,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(focusSkill, otherSkill),
                ReplayGameSoundData.EMPTY
        );
    }

    @Test
    void hiddenIdentityMasksNonFocusRolesInToastsAndEndingsForClassicAndKinetic() {
        UUID focusId = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
        UUID otherId = UUID.fromString("00000000-0000-0000-0000-0000000000b2");
        LastMatchReplay replay = sampleReplay(focusId, otherId);
        ReplayBoardModel model = new ReplayBoardModel(replay, new ReplayTimeline(replay));

        ReplayExportContentOptions opts = ReplayExportContentOptions.defaultsFor(ExportMode.PERSONAL, focusId)
                .toBuilder()
                .identityReveal(IdentityReveal.HIDDEN)
                .showSkillToasts(true)
                .build();
        var film = ReplayCinemaDirector.direct(replay, null, opts);
        var classic = new ReplayVideoOverlay(film, model, false, ReplayExportQuality.DEFAULT);
        var kinetic = new ReplayKineticOverlay(classic);

        // 1) Skill toasts: focus player keeps role & color; non-focus player hides BOTH role & color
        var toasts = ReplaySkillFallbackHud.collectActive(model, 50.0, null, id -> classic.roleRevealed(id, 50.0));
        assertEquals(2, toasts.size());
        var focusToast = toasts.stream().filter(t -> t.id() == 1).findFirst().orElseThrow();
        var otherToast = toasts.stream().filter(t -> t.id() == 2).findFirst().orElseThrow();
        assertFalse(focusToast.roleName().isBlank(), "Focus player toast should show their role");
        assertEquals(0xFF38BDF8, focusToast.accentColor());
        assertEquals("", otherToast.roleName(), "Non-focus player toast must hide role text");
        assertEquals(ReplayPalette.TEXT_MUTED, otherToast.accentColor(), "Non-focus toast must mask accent color");

        // 2) Classic ending helpers: focus keeps role; non-focus winner/MVP/leaderboard masked to ???
        ReplayBoardModel.Actor focusActor = model.participant(focusId);
        ReplayBoardModel.Actor otherActor = model.participant(otherId);
        double endTick = replay.durationTicks();
        assertEquals(focusActor.role, classic.displayRole(focusActor, endTick));
        assertEquals("???", classic.displayRole(otherActor, endTick).getString());
        assertEquals(ReplayPalette.TEXT_MUTED, classic.displayRoleColor(otherActor, endTick));

        // 3) Kinetic ending data (Victory, MVP, Outro leaderboard)
        var victory = kinetic.victoryData();
        var kineticFocusWin = victory.winners().stream().filter(p -> focusId.equals(p.id())).findFirst().orElseThrow();
        var kineticOtherWin = victory.winners().stream().filter(p -> otherId.equals(p.id())).findFirst().orElseThrow();
        assertEquals(focusActor.role, kineticFocusWin.role());
        assertEquals("???", kineticOtherWin.role().getString());
        assertEquals(ReplayPalette.TEXT_MUTED, kineticOtherWin.color());

        var mvp = kinetic.mvpData(otherActor);
        assertEquals("???", mvp.who().role().getString());
        assertEquals(ReplayPalette.TEXT_MUTED, mvp.who().color());

        var outro = kinetic.outroData(1.0, 5.0);
        var kineticOtherRow = outro.rows().stream().filter(r -> otherId.equals(r.who().id())).findFirst().orElseThrow();
        assertEquals("???", kineticOtherRow.who().role().getString());
        assertEquals(ReplayPalette.TEXT_MUTED, kineticOtherRow.who().color());
    }

    @Test
    void hiddenIdentityWithNoFocusPlayerMasksEveryPlayerInBothStyles() {
        UUID p1 = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
        UUID p2 = UUID.fromString("00000000-0000-0000-0000-0000000000d2");
        LastMatchReplay replay = sampleReplay(p1, p2);
        ReplayBoardModel model = new ReplayBoardModel(replay, new ReplayTimeline(replay));

        ReplayExportContentOptions opts = ReplayExportContentOptions.defaultsFor(ExportMode.SHORT, null)
                .toBuilder()
                .identityReveal(IdentityReveal.HIDDEN)
                .showSkillToasts(true)
                .build();
        var film = ReplayCinemaDirector.direct(replay, null, opts);
        var classic = new ReplayVideoOverlay(film, model, false, ReplayExportQuality.DEFAULT);
        var kinetic = new ReplayKineticOverlay(classic);

        var toasts = ReplaySkillFallbackHud.collectActive(model, 50.0, null, id -> classic.roleRevealed(id, 50.0));
        assertEquals(2, toasts.size());
        for (var toast : toasts) {
            assertEquals("", toast.roleName(), "No-focus HIDDEN export must hide every toast role");
            assertEquals(ReplayPalette.TEXT_MUTED, toast.accentColor());
        }

        double endTick = replay.durationTicks();
        for (var actor : model.actors) {
            assertEquals("???", classic.displayRole(actor, endTick).getString());
            assertEquals(ReplayPalette.TEXT_MUTED, classic.displayRoleColor(actor, endTick));
        }

        for (var w : kinetic.victoryData().winners()) {
            assertEquals("???", w.role().getString());
            assertEquals(ReplayPalette.TEXT_MUTED, w.color());
        }
        assertEquals("???", kinetic.mvpData(model.mvp).who().role().getString());
        for (var row : kinetic.outroData(1.0, 5.0).rows()) {
            assertEquals("???", row.who().role().getString());
            assertEquals(ReplayPalette.TEXT_MUTED, row.who().color());
        }
    }
}

package com.habitrain.core.scene.client.replay;

import com.habitrain.core.client.gui.GameEndTransitionScreen;
import com.habitrain.core.client.gui.OptionVoteScreen;
import com.habitrain.core.client.gui.VoteLaunchTransitionScreen;
import io.wifi.starrailexpress.client.gui.screen.MapVoteScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for foreground replay video export interacting with match start/vote/transition screens.
 */
class ReplayExportForegroundLifecycleTest {

    private static final Unsafe UNSAFE = loadUnsafe();

    private static Unsafe loadUnsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) throws InstantiationException {
        return (T) UNSAFE.allocateInstance(type);
    }

    private static final class DummyScreen extends Screen {
        DummyScreen() {
            super(Component.literal("dummy"));
        }
    }

    /**
     * Minimal Minecraft stub allocated via Unsafe so Screen/ReplayExportClient methods can be exercised
     * without booting GLFW or the full Minecraft client.
     */
    private static final class FakeMinecraft extends Minecraft {
        List<Screen> screenHistory;

        FakeMinecraft() {
            super(null);
        }

        @Override
        public void setScreen(@Nullable Screen next) {
            this.screen = next;
            if (screenHistory != null) {
                screenHistory.add(next);
            }
        }

        @Override
        public @Nullable ClientPacketListener getConnection() {
            return null;
        }
    }

    private static FakeMinecraft newFakeMinecraft() throws Exception {
        FakeMinecraft mc = allocate(FakeMinecraft.class);
        mc.screenHistory = new ArrayList<>();
        return mc;
    }

    private static void setStaticField(String name, @Nullable Object value) throws Exception {
        Field f = ReplayExportClient.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    private static @Nullable Object getStaticField(String name) throws Exception {
        Field f = ReplayExportClient.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    private static void setScreenMinecraft(Screen screen, Minecraft mc) throws Exception {
        Field f = Screen.class.getDeclaredField("minecraft");
        f.setAccessible(true);
        f.set(screen, mc);
    }

    @AfterEach
    void resetReplayExportClientState() throws Exception {
        setStaticField("foregroundId", null);
        setStaticField("previousScreen", null);
        setStaticField("liveMatch", false);
        setStaticField("video", null);
        setStaticField("voiceSource", null);
        setStaticField("lastStartError", null);
        setStaticField("finishedAt", 0L);
        setStaticField("pinnedRound", null);
    }

    @Test
    void sanitizeReturnScreenStripsPlaybackScreenDirectlyAndThroughNestedOptionVote() throws Exception {
        var playback = new ReplayExportClient.PlaybackScreen();
        assertTrue(ReplayExportClient.isForegroundScreen(playback));
        assertNull(OptionVoteScreen.sanitizeReturnScreen(playback),
                "OptionVoteScreen/VoteLaunchTransitionScreen must never capture PlaybackScreen as return parent");

        var nestedVote = allocate(OptionVoteScreen.class);
        Field parentField = OptionVoteScreen.class.getDeclaredField("parent");
        parentField.setAccessible(true);
        parentField.set(nestedVote, playback);
        assertNull(OptionVoteScreen.sanitizeReturnScreen(nestedVote),
                "Nested OptionVoteScreen wrapping PlaybackScreen must sanitize to null");

        var normal = new DummyScreen();
        assertSame(normal, OptionVoteScreen.sanitizeReturnScreen(normal),
                "Regular non-restricted screens must still be preserved by sanitizeReturnScreen");
    }

    @Test
    void classifyForeignScreenYieldsToTransitionsAndLoadingAndCancelsUnexpectedScreens() throws Exception {
        var previous = new DummyScreen();
        var exportScreen = allocate(ReplayExportScreen.class);
        var controlsScreen = allocate(ReplayBoardControlsScreen.class);
        var receiving = allocate(ReceivingLevelScreen.class);
        var progress = allocate(ProgressScreen.class);
        var genericMsg = allocate(GenericMessageScreen.class);
        var launchTransition = allocate(VoteLaunchTransitionScreen.class);
        var endTransition = allocate(GameEndTransitionScreen.class);
        var death = allocate(DeathScreen.class);
        var pause = allocate(PauseScreen.class);
        var optionVote = allocate(OptionVoteScreen.class);
        var mapVote = allocate(MapVoteScreen.class);
        var unknown = new DummyScreen();

        assertEquals(ReplayExportClient.ForegroundScreenAction.REASSERT_PLAYBACK,
                ReplayExportClient.classifyForeignScreen(null, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.REASSERT_PLAYBACK,
                ReplayExportClient.classifyForeignScreen(previous, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.REASSERT_PLAYBACK,
                ReplayExportClient.classifyForeignScreen(exportScreen, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.REASSERT_PLAYBACK,
                ReplayExportClient.classifyForeignScreen(controlsScreen, previous));

        assertEquals(ReplayExportClient.ForegroundScreenAction.YIELD,
                ReplayExportClient.classifyForeignScreen(receiving, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.YIELD,
                ReplayExportClient.classifyForeignScreen(progress, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.YIELD,
                ReplayExportClient.classifyForeignScreen(genericMsg, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.YIELD,
                ReplayExportClient.classifyForeignScreen(launchTransition, previous),
                "VoteLaunchTransitionScreen must be yielded to, never overwritten mid-transition");
        assertEquals(ReplayExportClient.ForegroundScreenAction.YIELD,
                ReplayExportClient.classifyForeignScreen(endTransition, previous),
                "GameEndTransitionScreen must be yielded to, never overwritten mid-transition");

        assertEquals(ReplayExportClient.ForegroundScreenAction.CANCEL_AND_LEAVE,
                ReplayExportClient.classifyForeignScreen(death, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.CANCEL_AND_LEAVE,
                ReplayExportClient.classifyForeignScreen(pause, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.CANCEL_AND_LEAVE,
                ReplayExportClient.classifyForeignScreen(optionVote, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.CANCEL_AND_LEAVE,
                ReplayExportClient.classifyForeignScreen(mapVote, previous));
        assertEquals(ReplayExportClient.ForegroundScreenAction.CANCEL_AND_LEAVE,
                ReplayExportClient.classifyForeignScreen(unknown, previous));
    }

    @Test
    void externalScreenGuardProtectsActivePlaybackScreenFromCloseUiAndUpstreamMapVote() throws Exception {
        var playback = new ReplayExportClient.PlaybackScreen();
        var previous = new DummyScreen();
        var mapVote = allocate(MapVoteScreen.class);
        var death = allocate(DeathScreen.class);

        // Inactive foreground export must never block any screen transition.
        assertFalse(ReplayExportClient.shouldBlockExternalScreen(playback, null));
        assertFalse(ReplayExportClient.shouldBlockExternalScreen(playback, mapVote));

        // Active foreground export protects PlaybackScreen from CloseUiPayload (null) and MapVoteScreen.
        setStaticField("foregroundId", UUID.randomUUID());
        setStaticField("previousScreen", previous);

        assertTrue(ReplayExportClient.shouldBlockExternalScreen(playback, null),
                "CloseUiPayload setScreen(null) must be blocked while foreground export is active");
        assertNull(getStaticField("previousScreen"),
                "External CloseUiPayload must drop stale lobby previousScreen");
        assertTrue(ReplayExportClient.shouldBlockExternalScreen(playback, mapVote),
                "Upstream MapVoteScreen must not interrupt active foreground export");
        assertFalse(ReplayExportClient.shouldBlockExternalScreen(playback, death),
                "DeathScreen must still be allowed during foreground export");
        assertFalse(ReplayExportClient.shouldBlockExternalScreen(previous, null),
                "Non-PlaybackScreen must not be blocked");
    }

    @Test
    void orphanedPlaybackScreenCanAlwaysExitViaOnCloseEscapeAndTick() throws Exception {
        // Case 1: Pressing Esc / Screen.onClose() on an orphaned PlaybackScreen (foreground == false) must close it.
        FakeMinecraft mc1 = newFakeMinecraft();
        var orphan1 = new ReplayExportClient.PlaybackScreen();
        setScreenMinecraft(orphan1, mc1);
        mc1.screen = orphan1;

        orphan1.onClose();
        assertNull(mc1.screen, "Orphaned PlaybackScreen.onClose() must always dismiss itself");

        // Case 2: ReplayExportClient.cancelInBackground() on an orphaned PlaybackScreen must dismiss it.
        FakeMinecraft mc2 = newFakeMinecraft();
        var orphan2 = new ReplayExportClient.PlaybackScreen();
        mc2.screen = orphan2;

        assertTrue(ReplayExportClient.cancelInBackground(mc2));
        assertNull(mc2.screen, "cancelInBackground must dismiss an orphaned PlaybackScreen");

        // Case 3: PlaybackScreen.tick() self-heals an orphaned PlaybackScreen without requiring Esc.
        FakeMinecraft mc3 = newFakeMinecraft();
        var orphan3 = new ReplayExportClient.PlaybackScreen();
        setScreenMinecraft(orphan3, mc3);
        mc3.screen = orphan3;

        orphan3.tick();
        assertNull(mc3.screen, "Orphaned PlaybackScreen.tick() must self-dismiss");

        // Case 4: ReplayExportClient.tickForeground() self-heals an orphaned PlaybackScreen even when !foreground().
        FakeMinecraft mc4 = newFakeMinecraft();
        var orphan4 = new ReplayExportClient.PlaybackScreen();
        mc4.screen = orphan4;

        ReplayExportClient.tickForeground(mc4);
        assertNull(mc4.screen, "tickForeground must clear orphaned PlaybackScreen when foreground is inactive");
    }

    @Test
    void activeForegroundCancelAfterMatchStartingExitsCleanlyToLiveMatchWithoutBlocking() throws Exception {
        FakeMinecraft mc = newFakeMinecraft();
        var playback = new ReplayExportClient.PlaybackScreen();
        var lobbyExportScreen = new DummyScreen();
        setScreenMinecraft(playback, mc);
        mc.screen = playback;

        setStaticField("foregroundId", UUID.randomUUID());
        setStaticField("previousScreen", lobbyExportScreen);

        // Match starts during foreground export: stays in foreground, marks liveMatch and clears lobby return screen.
        ReplayExportClient.onMatchStarting(mc);
        assertTrue(ReplayExportClient.foreground());
        assertEquals(Boolean.TRUE, getStaticField("liveMatch"));
        assertNull(getStaticField("previousScreen"));

        // Player presses Esc to stop exporting and return to the live match.
        assertTrue(ReplayExportClient.cancelInBackground(mc));
        assertFalse(ReplayExportClient.foreground());
        assertNull(mc.screen, "Exiting foreground export after match start must return directly to live match (null screen)");
        assertFalse(ReplayExportClient.shouldBlockExternalScreen(playback, null),
                "After leaving foreground, screen transitions must no longer be blocked");
    }
}

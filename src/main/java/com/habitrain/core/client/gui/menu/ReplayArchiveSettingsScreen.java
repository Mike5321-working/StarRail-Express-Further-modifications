package com.habitrain.core.client.gui.menu;

import com.habitrain.core.game.sre.replay.ReplayColdPolicy;
import com.habitrain.core.network.replay.ReplayArchivePackets;
import com.habitrain.core.network.replay.ReplayArchivePackets.ColdArchiveConfigUpdateC2S;
import com.habitrain.core.network.replay.ReplayArchivePackets.ColdArchiveStatusS2C;
import com.habitrain.core.network.replay.ReplayArchivePackets.Settings;
import com.habitrain.core.network.replay.ReplayArchivePackets.VoiceRecordingSettings;
import com.habitrain.core.scene.client.ReplayHistoryClient;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Star-Night Express Art Deco two-tab settings screen for server replay storage:
 * <ul>
 *   <li>Tab 0: Hot/Cold storage quotas, live dual usage bars, quarantine health, multi-track voice
 *       recording policy, and local client cache cleanup.</li>
 *   <li>Tab 1: Remote cold archive transfer configuration (enable switch, MC port multiplexing vs
 *       dedicated port, schedule window & timezone, online player / active match checks, compression,
 *       batch size, bandwidth throttling, auto-cleanup, masked SCRAM password setter, and one-shot
 *       10-minute test pass).</li>
 * </ul>
 */
final class ReplayArchiveSettingsScreen extends Screen {
    private static final long GIB = 1L << 30;
    private static final long MIB = 1L << 20;
    private static final long KIB = 1L << 10;
    private static final int TAB_STORAGE = 0;
    private static final int TAB_TRANSFER = 1;
    private static final int PANEL_H = 228;
    private static final int[] COMP_LEVELS = {0, 1, 6, 9};

    // Star-Night Express palette (mirrors ReplayPalette / RailArt)
    private static final int NIGHT_0 = 0xF504060D;
    private static final int NIGHT_2 = 0xF2111A33;
    private static final int CARD_BG = 0xAA070B18;
    private static final int BRASS_DIM = 0xFF8A6A35;
    private static final int BRASS = 0xFFD0A658;
    private static final int BRASS_LIGHT = 0xFFF4D894;
    private static final int CHAMPAGNE = 0xFFFFF4DA;
    private static final int TEXT = 0xFFEEE8DA;
    private static final int TEXT_MUTED = 0xFF9EA7BE;
    private static final int TEAL = 0xFF6DCEC0;
    private static final int COLD_BLUE = 0xFF6BB7FF;
    private static final int WARN = 0xFFFFB55E;
    private static final int RUBY = 0xFFFF5A64;

    private final Screen parent;
    private int activeTab = TAB_STORAGE;
    private Settings shown, sentAgainst;
    private VoiceRecordingSettings voiceShown, voiceSentAgainst;
    private ColdArchiveStatusS2C coldShown, coldSentAgainst;

    // Tab buttons
    private Button tabStorageBtn, tabTransferBtn;

    // Tab 0 widgets
    private EditBox hotLimitBox, coldLimitBox;
    private Button saveLimitsBtn, voiceRecordingBtn, clearCacheBtn, refreshBtn, copyBtn, backStorageBtn;

    // Tab 1 widgets
    private Button coldEnableBtn, portModeBtn, scheduleBtn, matchPauseBtn, abortJoinBtn, compLevelBtn, autoDeleteBtn;
    private Button pwdClearBtn, manualPassBtn, saveColdBtn, backTransferBtn;
    private EditBox standalonePortBox, winStartBox, winEndBox, zoneBox, maxOnlineBox, batchMiBBox, bwLimitBox, newPasswordBox;

    private final List<AbstractWidget> storageWidgets = new ArrayList<>();
    private final List<AbstractWidget> transferWidgets = new ArrayList<>();

    private long sentAt, voiceSentAt, coldSentAt;
    private boolean refreshOnOpen;
    private boolean limitConflict;
    private boolean clearedLocalHint;
    private boolean coldSavedHint;
    private boolean coldDraftInitialized;

    // Drafts
    private String hotDraft = "";
    private String coldLimitDraft = "30";
    private boolean draftTransferEnabled;
    private boolean draftMultiplexPort = true;
    private String draftPort = String.valueOf(ReplayColdPolicy.DEFAULT_STANDALONE_PORT);
    private boolean draftScheduleEnabled = true;
    private String draftWinStart = ReplayColdPolicy.formatMinuteOfDay(ReplayColdPolicy.DEFAULT_WINDOW_START_MINUTE);
    private String draftWinEnd = ReplayColdPolicy.formatMinuteOfDay(ReplayColdPolicy.DEFAULT_WINDOW_END_MINUTE);
    private String draftZone = "";
    private String draftMaxOnline = "0";
    private boolean draftPauseMatch = true;
    private boolean draftAbortJoin = true;
    private int draftCompLevel = ReplayColdPolicy.DEFAULT_COMPRESSION_LEVEL;
    private String draftBatchMiB = String.valueOf(ReplayColdPolicy.DEFAULT_MAX_BATCH_MIB);
    private String draftBwLimit = String.valueOf(ReplayColdPolicy.DEFAULT_BANDWIDTH_MIBPS);
    private boolean draftAutoDelete = true;
    private String draftNewPassword = "";
    private boolean draftClearPassword;

    private int left, panelWidth, top, panelHeight;

    ReplayArchiveSettingsScreen(Screen parent) {
        super(tr("title"));
        this.parent = parent;
        shown = ReplayHistoryClient.settings();
        voiceShown = ReplayHistoryClient.voiceSettings();
        coldShown = ReplayHistoryClient.coldSettings();
        if (shown != null) hotDraft = size(shown.limit());
        if (coldShown != null) loadColdDraftFrom(coldShown);
        refreshOnOpen = ReplayHistoryClient.supported();
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("screen.habitrain_core.replay_storage." + key, args);
    }

    private void loadColdDraftFrom(ColdArchiveStatusS2C s) {
        coldLimitDraft = s.coldLimit() == 0L ? "0" : size(s.coldLimit());
        draftTransferEnabled = s.transferEnabled();
        draftMultiplexPort = s.multiplexMinecraftPort();
        draftPort = String.valueOf(s.standalonePort());
        draftScheduleEnabled = s.scheduleEnabled();
        draftWinStart = ReplayColdPolicy.formatMinuteOfDay(s.windowStartMinute());
        draftWinEnd = ReplayColdPolicy.formatMinuteOfDay(s.windowEndMinute());
        draftZone = s.zoneId() == null ? "" : s.zoneId();
        draftMaxOnline = String.valueOf(s.maxOnlinePlayers());
        draftPauseMatch = s.pauseDuringActiveMatch();
        draftAbortJoin = s.abortOnPlayerJoin();
        draftCompLevel = ReplayColdPolicy.normalizeCompressionLevel(s.compressionLevel());
        draftBatchMiB = String.valueOf(s.maxBatchMiB());
        draftBwLimit = String.valueOf(s.bandwidthLimitMiBps());
        draftAutoDelete = s.autoDeleteAfterTransfer();
        draftNewPassword = "";
        draftClearPassword = false;
        coldDraftInitialized = true;
        syncEditBoxesFromDraft();
    }

    private void syncEditBoxesFromDraft() {
        if (coldLimitBox != null) coldLimitBox.setValue(coldLimitDraft);
        if (standalonePortBox != null) standalonePortBox.setValue(draftPort);
        if (winStartBox != null) winStartBox.setValue(draftWinStart);
        if (winEndBox != null) winEndBox.setValue(draftWinEnd);
        if (zoneBox != null) zoneBox.setValue(draftZone);
        if (maxOnlineBox != null) maxOnlineBox.setValue(draftMaxOnline);
        if (batchMiBBox != null) batchMiBBox.setValue(draftBatchMiB);
        if (bwLimitBox != null) bwLimitBox.setValue(draftBwLimit);
        if (newPasswordBox != null) newPasswordBox.setValue(draftNewPassword);
    }

    @Override protected void init() {
        storageWidgets.clear();
        transferWidgets.clear();

        panelWidth = Math.max(300, Math.min(width - 16, 496));
        panelHeight = Math.min(height - 8, PANEL_H);
        left = (width - panelWidth) / 2;
        top = Math.max(4, (height - panelHeight) / 2);

        int innerX = left + 12;
        int innerW = panelWidth - 24;
        int gap = 6;

        // Top tab bar
        int tabY = top + 23;
        int tabW = (innerW - gap) / 2;
        tabStorageBtn = addRenderableWidget(Button.builder(tr("tab_storage"), b -> switchTab(TAB_STORAGE))
                .bounds(innerX, tabY, tabW, 18).build());
        tabTransferBtn = addRenderableWidget(Button.builder(tr("tab_transfer"), b -> switchTab(TAB_TRANSFER))
                .bounds(innerX + tabW + gap, tabY, innerW - tabW - gap, 18).build());

        initStorageTab(innerX, innerW, gap);
        initTransferTab(innerX, innerW, gap);

        applyTabVisibility();
        tick();
    }

    private void initStorageTab(int innerX, int innerW, int gap) {
        int colW = (innerW - gap * 2) / 3;
        int limitY = top + 135;
        int saveW = Math.min(84, Math.max(66, colW - 12));
        int boxW = (innerW - saveW - gap * 2) / 2;

        hotLimitBox = addStorage(new EditBox(font, innerX, limitY, boxW, 18, tr("hot_limit_label")));
        hotLimitBox.setMaxLength(15);
        hotLimitBox.setFilter(s -> s.matches("[0-9]{0,4}([.,][0-9]{0,6})?"));
        hotLimitBox.setValue(hotDraft);
        hotLimitBox.setResponder(s -> hotDraft = s);

        coldLimitBox = addStorage(new EditBox(font, innerX + boxW + gap, limitY, boxW, 18, tr("cold_limit_label")));
        coldLimitBox.setMaxLength(15);
        coldLimitBox.setFilter(s -> s.matches("[0-9]{0,4}([.,][0-9]{0,6})?"));
        coldLimitBox.setValue(coldLimitDraft);
        coldLimitBox.setResponder(s -> coldLimitDraft = s);

        saveLimitsBtn = addStorage(Button.builder(tr("save_limits"), b -> submitStorageLimits())
                .bounds(innerX + (boxW + gap) * 2, limitY, innerW - (boxW + gap) * 2, 18).build());

        int audioY = top + 178;
        voiceRecordingBtn = addStorage(Button.builder(tr("voice_loading"), b -> {
            if (voiceShown == null || !ReplayHistoryClient.setVoiceRecording(!voiceShown.enabled())) return;
            voiceSentAgainst = voiceShown;
            voiceSentAt = System.nanoTime();
            tick();
        }).bounds(innerX, audioY, innerW - colW - gap, 18).build());
        voiceRecordingBtn.setTooltip(Tooltip.create(tr("voice_tip_v2")));

        clearCacheBtn = addStorage(Button.builder(tr("clear_local"), b -> {
            ReplayHistoryClient.clearDiskCache();
            clearedLocalHint = true;
        }).bounds(innerX + innerW - colW, audioY, colW, 18).build());
        clearCacheBtn.setTooltip(Tooltip.create(tr("local_policy_v2")));

        int bottomY = top + 202;
        refreshBtn = addStorage(Button.builder(tr("refresh"), b -> {
            clearedLocalHint = false;
            coldSavedHint = false;
            submitHotLimit(0);
        }).bounds(innerX, bottomY, colW, 18).build());

        copyBtn = addStorage(Button.builder(tr("copy"), b -> {
            if (shown != null && !shown.path().isEmpty()) {
                minecraft.keyboardHandler.setClipboard(shown.path());
            }
        }).bounds(innerX + colW + gap, bottomY, colW, 18).build());
        copyBtn.setTooltip(Tooltip.create(tr("copy_tip")));

        backStorageBtn = addStorage(Button.builder(CommonComponents.GUI_BACK, b -> onClose())
                .bounds(innerX + (colW + gap) * 2, bottomY, innerW - (colW + gap) * 2, 18).build());
    }

    private void initTransferTab(int innerX, int innerW, int gap) {
        // Row 1: Enable | Port mode | Standalone port input
        int r1Y = top + 46;
        int portBoxW = 58;
        int toggleW = (innerW - portBoxW - gap * 2) / 2;
        coldEnableBtn = addTransfer(Button.builder(tr("cold_enable_off"), b -> {
            draftTransferEnabled = !draftTransferEnabled;
            coldSavedHint = false;
            tick();
        }).bounds(innerX, r1Y, toggleW, 18).build());
        coldEnableBtn.setTooltip(Tooltip.create(tr("cold_enable_tip")));

        portModeBtn = addTransfer(Button.builder(tr("port_multiplex"), b -> {
            draftMultiplexPort = !draftMultiplexPort;
            coldSavedHint = false;
            tick();
        }).bounds(innerX + toggleW + gap, r1Y, toggleW, 18).build());
        portModeBtn.setTooltip(Tooltip.create(tr("port_tip")));

        standalonePortBox = addTransfer(new EditBox(font, innerX + (toggleW + gap) * 2, r1Y, innerW - (toggleW + gap) * 2, 18, tr("port_input")));
        standalonePortBox.setMaxLength(5);
        standalonePortBox.setFilter(s -> s.matches("[0-9]{0,5}"));
        standalonePortBox.setValue(draftPort);
        standalonePortBox.setResponder(s -> { draftPort = s; coldSavedHint = false; });

        // Row 2: Schedule toggle | Start HH:mm | End HH:mm | Zone
        int r2Y = top + 77;
        int schedBtnW = (int) (innerW * 0.34f);
        int timeW = 56;
        int zoneW = innerW - schedBtnW - timeW * 2 - gap * 3;
        scheduleBtn = addTransfer(Button.builder(tr("schedule_on"), b -> {
            draftScheduleEnabled = !draftScheduleEnabled;
            coldSavedHint = false;
            tick();
        }).bounds(innerX, r2Y, schedBtnW, 18).build());
        scheduleBtn.setTooltip(Tooltip.create(tr("schedule_tip")));

        winStartBox = addTransfer(new EditBox(font, innerX + schedBtnW + gap, r2Y, timeW, 18, tr("window_start")));
        winStartBox.setMaxLength(5);
        winStartBox.setFilter(s -> s.matches("[0-9:]{0,5}"));
        winStartBox.setValue(draftWinStart);
        winStartBox.setResponder(s -> { draftWinStart = s; coldSavedHint = false; });

        winEndBox = addTransfer(new EditBox(font, innerX + schedBtnW + gap * 2 + timeW, r2Y, timeW, 18, tr("window_end")));
        winEndBox.setMaxLength(5);
        winEndBox.setFilter(s -> s.matches("[0-9:]{0,5}"));
        winEndBox.setValue(draftWinEnd);
        winEndBox.setResponder(s -> { draftWinEnd = s; coldSavedHint = false; });

        zoneBox = addTransfer(new EditBox(font, innerX + schedBtnW + gap * 3 + timeW * 2, r2Y, Math.max(48, zoneW), 18, tr("zone_label")));
        zoneBox.setMaxLength(64);
        zoneBox.setValue(draftZone);
        zoneBox.setResponder(s -> { draftZone = s; coldSavedHint = false; });

        // Row 3: Max online players | Pause in match | Abort on player join
        int r3Y = top + 108;
        int onlineW = (int) (innerW * 0.28f);
        int boolW = (innerW - onlineW - gap * 2) / 2;
        maxOnlineBox = addTransfer(new EditBox(font, innerX, r3Y, onlineW, 18, tr("max_online_label")));
        maxOnlineBox.setMaxLength(3);
        maxOnlineBox.setFilter(s -> s.matches("[0-9]{0,3}"));
        maxOnlineBox.setValue(draftMaxOnline);
        maxOnlineBox.setResponder(s -> { draftMaxOnline = s; coldSavedHint = false; });

        matchPauseBtn = addTransfer(Button.builder(tr("match_pause_on"), b -> {
            draftPauseMatch = !draftPauseMatch;
            coldSavedHint = false;
            tick();
        }).bounds(innerX + onlineW + gap, r3Y, boolW, 18).build());

        abortJoinBtn = addTransfer(Button.builder(tr("abort_join_on"), b -> {
            draftAbortJoin = !draftAbortJoin;
            coldSavedHint = false;
            tick();
        }).bounds(innerX + onlineW + gap * 2 + boolW, r3Y, innerW - onlineW - gap * 2 - boolW, 18).build());

        // Row 4: Compression level | Max batch MiB | Bandwidth limit MiB/s | Auto-delete
        int r4Y = top + 139;
        int compW = (int) (innerW * 0.25f);
        int batchW = (int) (innerW * 0.21f);
        int bwW = (int) (innerW * 0.22f);
        int autoDelW = innerW - compW - batchW - bwW - gap * 3;
        compLevelBtn = addTransfer(Button.builder(tr("comp_level", draftCompLevel), b -> {
            draftCompLevel = nextCompLevel(draftCompLevel);
            coldSavedHint = false;
            tick();
        }).bounds(innerX, r4Y, compW, 18).build());
        compLevelBtn.setTooltip(Tooltip.create(tr("comp_tip")));

        batchMiBBox = addTransfer(new EditBox(font, innerX + compW + gap, r4Y, batchW, 18, tr("batch_mib_label")));
        batchMiBBox.setMaxLength(4);
        batchMiBBox.setFilter(s -> s.matches("[0-9]{0,4}"));
        batchMiBBox.setValue(draftBatchMiB);
        batchMiBBox.setResponder(s -> { draftBatchMiB = s; coldSavedHint = false; });

        bwLimitBox = addTransfer(new EditBox(font, innerX + compW + batchW + gap * 2, r4Y, bwW, 18, tr("bw_label")));
        bwLimitBox.setMaxLength(4);
        bwLimitBox.setFilter(s -> s.matches("[0-9]{0,4}"));
        bwLimitBox.setValue(draftBwLimit);
        bwLimitBox.setResponder(s -> { draftBwLimit = s; coldSavedHint = false; });

        autoDeleteBtn = addTransfer(Button.builder(tr("autodel_on"), b -> {
            draftAutoDelete = !draftAutoDelete;
            coldSavedHint = false;
            tick();
        }).bounds(innerX + compW + batchW + bwW + gap * 3, r4Y, Math.max(64, autoDelW), 18).build());
        autoDeleteBtn.setTooltip(Tooltip.create(tr("autodel_tip")));

        // Row 5: New masked password | Clear password toggle
        int r5Y = top + 170;
        int clearPwdW = Math.min(116, Math.max(82, innerW / 3));
        newPasswordBox = addTransfer(new EditBox(font, innerX, r5Y, innerW - clearPwdW - gap, 18, tr("pwd_label")));
        newPasswordBox.setMaxLength(ReplayColdPolicy.MAX_PASSWORD_LENGTH);
        newPasswordBox.setFormatter((text, idx) -> FormattedCharSequence.forward("•".repeat(text.length()), Style.EMPTY));
        newPasswordBox.setValue(draftNewPassword);
        newPasswordBox.setResponder(s -> {
            draftNewPassword = s;
            if (!s.isEmpty()) draftClearPassword = false;
            coldSavedHint = false;
        });

        pwdClearBtn = addTransfer(Button.builder(tr("pwd_clear"), b -> {
            draftClearPassword = !draftClearPassword;
            if (draftClearPassword) {
                draftNewPassword = "";
                newPasswordBox.setValue("");
            }
            coldSavedHint = false;
            tick();
        }).bounds(innerX + innerW - clearPwdW, r5Y, clearPwdW, 18).build());
        pwdClearBtn.setTooltip(Tooltip.create(tr("pwd_tip")));

        // Row 6: Allow Once (10m) | Save Cold Config | Back
        int r6Y = top + 202;
        int passW = (int) (innerW * 0.35f);
        int saveW = (int) (innerW * 0.38f);
        int backW = innerW - passW - saveW - gap * 2;
        manualPassBtn = addTransfer(Button.builder(tr("manual_pass_grant"), b -> {
            if (coldShown == null) return;
            int action = coldShown.manualPassRemainingSec() > 0
                    ? ReplayArchivePackets.ACTION_COLD_REVOKE_MANUAL_PASS
                    : ReplayArchivePackets.ACTION_COLD_GRANT_MANUAL_PASS;
            if (ReplayHistoryClient.sendColdAction(action)) {
                coldSentAgainst = coldShown;
                coldSentAt = System.nanoTime();
                tick();
            }
        }).bounds(innerX, r6Y, passW, 18).build());
        manualPassBtn.setTooltip(Tooltip.create(tr("manual_pass_tip")));

        saveColdBtn = addTransfer(Button.builder(tr("save_cold"), b -> submitColdConfig())
                .bounds(innerX + passW + gap, r6Y, saveW, 18).build());

        backTransferBtn = addTransfer(Button.builder(CommonComponents.GUI_BACK, b -> onClose())
                .bounds(innerX + passW + saveW + gap * 2, r6Y, backW, 18).build());
    }

    private <T extends AbstractWidget> T addStorage(T w) {
        storageWidgets.add(w);
        return addRenderableWidget(w);
    }

    private <T extends AbstractWidget> T addTransfer(T w) {
        transferWidgets.add(w);
        return addRenderableWidget(w);
    }

    private void switchTab(int tab) {
        activeTab = tab;
        applyTabVisibility();
        if (tab == TAB_TRANSFER && ReplayHistoryClient.canManageColdArchive()) {
            ReplayHistoryClient.sendColdAction(ReplayArchivePackets.ACTION_COLD_REFRESH);
        }
        tick();
    }

    private void applyTabVisibility() {
        boolean storage = activeTab == TAB_STORAGE;
        for (AbstractWidget w : storageWidgets) w.visible = storage;
        for (AbstractWidget w : transferWidgets) w.visible = !storage;
    }

    private static int nextCompLevel(int current) {
        for (int i = 0; i < COMP_LEVELS.length; i++) {
            if (COMP_LEVELS[i] == current) return COMP_LEVELS[(i + 1) % COMP_LEVELS.length];
        }
        return ReplayColdPolicy.DEFAULT_COMPRESSION_LEVEL;
    }

    private static long hotBytes(String input) {
        try {
            long n = new BigDecimal(input.replace(',', '.')).multiply(BigDecimal.valueOf(GIB))
                    .setScale(0, RoundingMode.HALF_UP).longValueExact();
            return n >= MIB && n <= 1024L * GIB ? n : -1;
        } catch (ArithmeticException | NumberFormatException ignored) { return -1; }
    }

    private static long coldBytes(String input) {
        if (input == null || input.isBlank()) return -1;
        try {
            BigDecimal dec = new BigDecimal(input.replace(',', '.'));
            if (dec.compareTo(BigDecimal.ZERO) == 0) return 0L;
            long n = dec.multiply(BigDecimal.valueOf(GIB)).setScale(0, RoundingMode.HALF_UP).longValueExact();
            return ReplayColdPolicy.validColdLimit(n) ? n : -1;
        } catch (ArithmeticException | NumberFormatException ignored) { return -1; }
    }

    private static int parseIntInRange(String raw, int min, int max) {
        if (raw == null || raw.isBlank()) return -1;
        try {
            int v = Integer.parseInt(raw.trim());
            return v >= min && v <= max ? v : -1;
        } catch (NumberFormatException ignored) { return -1; }
    }

    private static String size(long value) {
        return BigDecimal.valueOf(value).divide(BigDecimal.valueOf(GIB), 4, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }

    private static String formatHumanBytes(long value) {
        if (value >= GIB) return String.format(Locale.ROOT, "%.2f GiB", value / (double) GIB);
        if (value >= MIB) return String.format(Locale.ROOT, "%.1f MiB", value / (double) MIB);
        if (value >= KIB) return String.format(Locale.ROOT, "%.1f KiB", value / (double) KIB);
        return value + " B";
    }

    private void submitHotLimit(long value) {
        if (value < 0 || value > 0 && (shown == null || limitConflict)
                || !ReplayHistoryClient.requestSettings(value, shown == null ? 0 : shown.limit())) return;
        sentAgainst = shown;
        sentAt = System.nanoTime();
    }

    private void submitStorageLimits() {
        long h = hotBytes(hotDraft);
        long c = coldBytes(coldLimitDraft);
        if (h < 0 || (coldShown != null && c < 0)) return;
        boolean hotChanged = shown != null && h != shown.limit();
        boolean coldChanged = coldShown != null && c != coldShown.coldLimit();
        if (hotChanged) {
            submitHotLimit(h);
        }
        if (coldChanged && coldShown != null) {
            ColdArchiveConfigUpdateC2S update = new ColdArchiveConfigUpdateC2S(
                    c,
                    coldShown.transferEnabled(),
                    coldShown.multiplexMinecraftPort(),
                    coldShown.standalonePort(),
                    coldShown.scheduleEnabled(),
                    coldShown.windowStartMinute(),
                    coldShown.windowEndMinute(),
                    coldShown.zoneId(),
                    coldShown.maxOnlinePlayers(),
                    coldShown.pauseDuringActiveMatch(),
                    coldShown.abortOnPlayerJoin(),
                    coldShown.compressionLevel(),
                    coldShown.maxBatchMiB(),
                    coldShown.bandwidthLimitMiBps(),
                    coldShown.autoDeleteAfterTransfer(),
                    ReplayArchivePackets.PASSWORD_KEEP,
                    ""
            );
            if (ReplayHistoryClient.updateColdConfig(update)) {
                coldSentAgainst = coldShown;
                coldSentAt = System.nanoTime();
            }
        }
    }

    private ColdArchiveConfigUpdateC2S buildColdUpdateOrNull() {
        long cLimit = coldBytes(coldLimitDraft);
        int port = parseIntInRange(draftPort, ReplayColdPolicy.MIN_PORT, ReplayColdPolicy.MAX_PORT);
        int startMin = ReplayColdPolicy.parseMinuteOfDay(draftWinStart);
        int endMin = ReplayColdPolicy.parseMinuteOfDay(draftWinEnd);
        int maxOnline = parseIntInRange(draftMaxOnline, 0, ReplayColdPolicy.MAX_ONLINE_PLAYERS_CAP);
        int batchMiB = parseIntInRange(draftBatchMiB, ReplayColdPolicy.MIN_BATCH_MIB, ReplayColdPolicy.MAX_BATCH_MIB);
        int bw = parseIntInRange(draftBwLimit, 0, ReplayColdPolicy.MAX_BANDWIDTH_MIBPS);
        if (cLimit < 0 || port < 0 || startMin < 0 || endMin < 0 || maxOnline < 0 || batchMiB < 0 || bw < 0
                || !ReplayColdPolicy.isValidZoneId(draftZone)) {
            return null;
        }
        int pwdAction;
        String pwd;
        if (!draftNewPassword.isEmpty()) {
            pwdAction = ReplayArchivePackets.PASSWORD_SET;
            pwd = draftNewPassword;
        } else if (draftClearPassword) {
            pwdAction = ReplayArchivePackets.PASSWORD_CLEAR;
            pwd = "";
        } else {
            pwdAction = ReplayArchivePackets.PASSWORD_KEEP;
            pwd = "";
        }
        return new ColdArchiveConfigUpdateC2S(
                cLimit,
                draftTransferEnabled,
                draftMultiplexPort,
                port,
                draftScheduleEnabled,
                startMin,
                endMin,
                draftZone.trim(),
                maxOnline,
                draftPauseMatch,
                draftAbortJoin,
                draftCompLevel,
                batchMiB,
                bw,
                draftAutoDelete,
                pwdAction,
                pwd
        );
    }

    private void submitColdConfig() {
        ColdArchiveConfigUpdateC2S update = buildColdUpdateOrNull();
        if (update == null || coldShown == null) return;
        if (ReplayHistoryClient.updateColdConfig(update)) {
            coldSentAgainst = coldShown;
            coldSentAt = System.nanoTime();
            coldSavedHint = false;
            tick();
        }
    }

    private boolean pending() {
        return refreshOnOpen || sentAt != 0 && System.nanoTime() - sentAt < 5_000_000_000L && sentAgainst == shown;
    }

    private boolean coldPending() {
        return coldSentAt != 0 && System.nanoTime() - coldSentAt < 5_000_000_000L && coldSentAgainst == coldShown;
    }

    @Override public void tick() {
        Settings incoming = ReplayHistoryClient.settings();
        if (shown != incoming) {
            if (incoming != null && (incoming.ok() || !incoming.path().isEmpty())) {
                boolean dirty = shown != null && !hotDraft.equals(size(shown.limit()));
                if (!dirty || hotBytes(hotDraft) == incoming.limit()) {
                    hotDraft = size(incoming.limit());
                    if (hotLimitBox != null) hotLimitBox.setValue(hotDraft);
                    limitConflict = false;
                } else if (shown.limit() != incoming.limit()) {
                    limitConflict = true;
                }
            }
            shown = incoming;
            sentAt = 0;
        }
        VoiceRecordingSettings incomingVoice = ReplayHistoryClient.voiceSettings();
        if (voiceShown != incomingVoice) {
            voiceShown = incomingVoice;
            voiceSentAt = 0;
        }
        ColdArchiveStatusS2C incomingCold = ReplayHistoryClient.coldSettings();
        if (coldShown != incomingCold) {
            boolean wasSaving = coldSentAt != 0;
            coldShown = incomingCold;
            coldSentAt = 0;
            if (incomingCold != null && (wasSaving || !coldDraftInitialized)) {
                loadColdDraftFrom(incomingCold);
                if (wasSaving && incomingCold.ok()) {
                    coldSavedHint = true;
                }
            }
        }
        if (refreshOnOpen && ReplayHistoryClient.canRequestSettings(0)) {
            refreshOnOpen = false;
            submitHotLimit(0);
        }

        tabStorageBtn.active = activeTab != TAB_STORAGE;
        tabTransferBtn.active = activeTab != TAB_TRANSFER;

        boolean busy = pending() || coldPending();
        boolean voicePending = voiceSentAt != 0 && System.nanoTime() - voiceSentAt < 5_000_000_000L
                && voiceSentAgainst == voiceShown;
        boolean voiceSupported = ReplayHistoryClient.canSetVoiceRecording();
        voiceRecordingBtn.active = ReplayHistoryClient.canRequestVoiceRecording() && voiceShown != null
                && voiceShown.editable() && !voicePending && !busy;
        String voiceKey;
        if (!voiceSupported) voiceKey = "voice_unavailable";
        else if (voicePending || pending()) voiceKey = "voice_loading";
        else if (voiceShown == null || voiceSentAt != 0 || !voiceShown.ok()) voiceKey = "voice_failed";
        else voiceKey = voiceShown.enabled() ? "voice_enabled_v2" : "voice_disabled_v2";
        voiceRecordingBtn.setMessage(tr(voiceKey));

        refreshBtn.active = ReplayHistoryClient.canRequestSettings(0) && !busy && !voicePending;
        copyBtn.active = shown != null && !shown.path().isEmpty();

        boolean storageEditable = shown != null && shown.editable() && !busy;
        boolean coldSupported = ReplayHistoryClient.canManageColdArchive() && coldShown != null;
        boolean coldEditable = coldSupported && coldShown.editable() && !busy;

        hotLimitBox.setEditable(storageEditable);
        coldLimitBox.setEditable(coldEditable);

        long hVal = hotBytes(hotDraft);
        long cVal = coldBytes(coldLimitDraft);
        boolean hotChanged = shown != null && hVal > 0 && hVal != shown.limit();
        boolean coldChanged = coldSupported && cVal >= 0 && cVal != coldShown.coldLimit();
        saveLimitsBtn.active = !busy && !voicePending && !limitConflict
                && ((hotChanged && storageEditable && ReplayHistoryClient.canRequestSettings(hVal))
                    || (coldChanged && coldEditable && ReplayHistoryClient.canSendColdControl()))
                && hVal > 0 && (!coldSupported || cVal >= 0);

        // Tab 1 controls
        coldEnableBtn.setMessage(tr(draftTransferEnabled ? "cold_enable_on" : "cold_enable_off"));
        portModeBtn.setMessage(tr(draftMultiplexPort ? "port_multiplex" : "port_standalone"));
        scheduleBtn.setMessage(tr(draftScheduleEnabled ? "schedule_on" : "schedule_off"));
        matchPauseBtn.setMessage(tr(draftPauseMatch ? "match_pause_on" : "match_pause_off"));
        abortJoinBtn.setMessage(tr(draftAbortJoin ? "abort_join_on" : "abort_join_off"));
        compLevelBtn.setMessage(tr("comp_level", draftCompLevel));
        autoDeleteBtn.setMessage(tr(draftAutoDelete ? "autodel_on" : "autodel_off"));
        pwdClearBtn.setMessage(tr(draftClearPassword ? "pwd_clear_marked" : "pwd_clear"));

        if (coldShown != null && coldShown.manualPassRemainingSec() > 0) {
            manualPassBtn.setMessage(tr("manual_pass_active", coldShown.manualPassRemainingSec()));
        } else {
            manualPassBtn.setMessage(tr("manual_pass_grant"));
        }

        coldEnableBtn.active = coldEditable;
        portModeBtn.active = coldEditable;
        standalonePortBox.setEditable(coldEditable && !draftMultiplexPort);
        scheduleBtn.active = coldEditable;
        winStartBox.setEditable(coldEditable && draftScheduleEnabled);
        winEndBox.setEditable(coldEditable && draftScheduleEnabled);
        zoneBox.setEditable(coldEditable);
        maxOnlineBox.setEditable(coldEditable);
        matchPauseBtn.active = coldEditable;
        abortJoinBtn.active = coldEditable;
        compLevelBtn.active = coldEditable;
        batchMiBBox.setEditable(coldEditable);
        bwLimitBox.setEditable(coldEditable);
        autoDeleteBtn.active = coldEditable;
        newPasswordBox.setEditable(coldEditable);
        pwdClearBtn.active = coldEditable && (coldShown.passwordConfigured() || draftClearPassword);
        manualPassBtn.active = coldEditable && ReplayHistoryClient.canSendColdControl();
        saveColdBtn.active = coldEditable && buildColdUpdateOrNull() != null && ReplayHistoryClient.canSendColdControl();
    }

    @Override public void renderBackground(GuiGraphics g, int mx, int my, float delta) {
        g.fillGradient(0, 0, width, height, 0x90040810, 0xCC040810);
        g.fillGradient(left, top, left + panelWidth, top + panelHeight, NIGHT_2, NIGHT_0);
        g.renderOutline(left, top, panelWidth, panelHeight, BRASS);
        g.renderOutline(left + 3, top + 3, panelWidth - 6, panelHeight - 6, 0x888A6A35);
        drawCornerAccent(g, left + 1, top + 1, 1, 1);
        drawCornerAccent(g, left + panelWidth - 2, top + 1, -1, 1);
        drawCornerAccent(g, left + 1, top + panelHeight - 2, 1, -1);
        drawCornerAccent(g, left + panelWidth - 2, top + panelHeight - 2, -1, -1);
    }

    private static void drawCornerAccent(GuiGraphics g, int x, int y, int dx, int dy) {
        for (int i = 0; i < 5; i++) {
            g.fill(x + dx * i, y + dy * (4 - i), x + dx * i + 1, y + dy * (4 - i) + 1, BRASS_LIGHT);
        }
    }

    private static void drawDiamond(GuiGraphics g, int cx, int cy, int color) {
        g.fill(cx, cy - 2, cx + 1, cy + 3, color);
        g.fill(cx - 1, cy - 1, cx + 2, cy + 2, color);
        g.fill(cx - 2, cy, cx + 3, cy + 1, color);
    }

    @Override public void render(GuiGraphics g, int mx, int my, float delta) {
        super.render(g, mx, my, delta);
        int innerX = left + 12;
        int innerW = panelWidth - 24;
        int cx = left + panelWidth / 2;
        int titleW = font.width(title);
        int ruleY = top + 13;
        int lx1 = cx - titleW / 2 - 12;
        int rx0 = cx + titleW / 2 + 12;
        if (lx1 > innerX + 6) {
            g.fill(innerX, ruleY, lx1, ruleY + 1, BRASS_DIM);
            drawDiamond(g, lx1 + 4, ruleY, BRASS_LIGHT);
        }
        if (innerX + innerW > rx0 + 6) {
            g.fill(rx0, ruleY, innerX + innerW, ruleY + 1, BRASS_DIM);
            drawDiamond(g, rx0 - 4, ruleY, BRASS_LIGHT);
        }
        g.drawCenteredString(font, title, cx, top + 9, BRASS_LIGHT);

        if (activeTab == TAB_STORAGE) {
            renderStorageTab(g, mx, my, innerX, innerW, cx);
        } else {
            renderTransferTab(g, mx, my, innerX, innerW);
        }
    }

    private void renderStorageTab(GuiGraphics g, int mx, int my, int innerX, int innerW, int cx) {
        int cardTop = top + 45;
        int cardH = 74;
        g.fill(innerX, cardTop, innerX + innerW, cardTop + cardH, CARD_BG);
        g.renderOutline(innerX, cardTop, innerW, cardH, 0x778A6A35);

        int padX = innerX + 8;
        int contentW = innerW - 16;
        if (shown != null) {
            // Hot tier usage
            long hotLim = Math.max(1L, shown.limit());
            double hotRatio = Math.clamp(shown.used() / (double) hotLim, 0.0, 1.0);
            int hotPct = (int) Math.round(hotRatio * 100.0);
            g.drawString(font, tr("hot_usage_pct", size(shown.used()), size(shown.limit()), hotPct), padX, cardTop + 4, TEXT, false);
            Component hotCnt = tr("round_count", shown.roundCount());
            g.drawString(font, hotCnt, padX + contentW - font.width(hotCnt), cardTop + 4, CHAMPAGNE, false);

            int hotBarY = cardTop + 15;
            long qBytes = Math.max(0L, Math.min(shown.used(), shown.quarantinedBytes()));
            long healthyBytes = Math.max(0L, shown.used() - qBytes);
            double healthyRatio = Math.clamp(healthyBytes / (double) hotLim, 0.0, 1.0);
            drawSegmentedBar(g, padX, hotBarY, contentW, 5, healthyRatio, hotRatio, hotRatio >= 0.90 ? WARN : TEAL, RUBY);

            // Cold tier usage
            int coldRowY = cardTop + 24;
            if (coldShown != null) {
                if (coldShown.coldLimit() <= 0L) {
                    g.drawString(font, tr("cold_disabled_usage"), padX, coldRowY, TEXT_MUTED, false);
                } else {
                    double coldRatio = Math.clamp(coldShown.coldUsed() / (double) coldShown.coldLimit(), 0.0, 1.0);
                    int coldPct = (int) Math.round(coldRatio * 100.0);
                    g.drawString(font, tr("cold_usage_pct", size(coldShown.coldUsed()), size(coldShown.coldLimit()), coldPct),
                            padX, coldRowY, TEXT, false);
                    drawBar(g, padX, coldRowY + 11, contentW, 5, coldRatio, coldRatio >= 0.90 ? WARN : COLD_BLUE);
                }
                Component coldCnt = tr("cold_round_count", coldShown.coldRoundCount());
                g.drawString(font, coldCnt, padX + contentW - font.width(coldCnt), coldRowY, COLD_BLUE, false);
            } else {
                g.drawString(font, tr("cold_unsupported"), padX, coldRowY, TEXT_MUTED, false);
            }

            // Quarantine + gate status row
            int qY = cardTop + 44;
            Component qText = shown.quarantinedCount() > 0
                    ? tr("quarantined_warn", shown.quarantinedCount(), formatHumanBytes(shown.quarantinedBytes()))
                    : tr("quarantined_clean");
            int qColor = shown.quarantinedCount() > 0 ? RUBY : TEAL;
            g.drawString(font, font.plainSubstrByWidth(qText.getString(), contentW), padX, qY, qColor, false);
            if (shown.quarantinedCount() > 0 && mx >= padX && mx < padX + contentW && my >= qY - 1 && my < qY + 11) {
                g.renderTooltip(font, tr("quarantined_tip"), mx, my);
            }

            // Path row
            int locY = cardTop + 58;
            Component locPrefix = tr("location_inline");
            int prefixW = font.width(locPrefix) + 4;
            g.drawString(font, locPrefix, padX, locY, TEXT_MUTED, false);
            String path = shown.path();
            int availPathW = Math.max(24, contentW - prefixW);
            String visible = font.width(path) <= availPathW
                    ? path : "…" + font.plainSubstrByWidth(path, Math.max(8, availPathW - font.width("…")), true);
            g.drawString(font, visible, padX + prefixW, locY, TEXT, false);
            if (mx >= padX && mx < padX + contentW && my >= locY - 1 && my < locY + 12 && !path.isEmpty()) {
                g.renderTooltip(font, Component.literal(path), mx, my);
            }
        } else {
            g.drawCenteredString(font, tr(ReplayHistoryClient.supported() ? "loading" : "connect"),
                    cx, cardTop + cardH / 2 - 4, TEXT_MUTED);
        }

        // Labels above hot/cold limit inputs
        g.drawString(font, font.plainSubstrByWidth(tr("hot_limit_label").getString(), hotLimitBox.getWidth()),
                hotLimitBox.getX(), hotLimitBox.getY() - 10, BRASS_LIGHT, false);
        g.drawString(font, font.plainSubstrByWidth(tr("cold_limit_label").getString(), coldLimitBox.getWidth()),
                coldLimitBox.getX(), coldLimitBox.getY() - 10, COLD_BLUE, false);

        // Status line
        Component status;
        int statusColor = TEXT_MUTED;
        if (!ReplayHistoryClient.supported()) status = tr("connect");
        else if (pending() || coldPending() || shown == null && sentAt == 0) status = tr("loading");
        else if (limitConflict) { status = tr("conflict"); statusColor = WARN; }
        else if (shown == null || sentAt != 0 || !shown.ok()) { status = tr("failed"); statusColor = RUBY; }
        else if (!shown.editable()) status = tr("admin");
        else if (hotBytes(hotDraft) < 0 || (coldShown != null && coldBytes(coldLimitDraft) < 0)) {
            status = tr("cold_range"); statusColor = WARN;
        } else if (clearedLocalHint) { status = tr("local_cleared"); statusColor = TEAL; }
        else status = tr("tiered_policy");
        g.drawString(font, font.plainSubstrByWidth(status.getString(), innerW), innerX, top + 156, statusColor, false);

        g.drawString(font, tr("audio_section"), innerX, voiceRecordingBtn.getY() - 10, BRASS_LIGHT, false);
    }

    private void renderTransferTab(GuiGraphics g, int mx, int my, int innerX, int innerW) {
        // Row captions
        g.drawString(font, tr("window_start"), winStartBox.getX(), winStartBox.getY() - 10, BRASS_LIGHT, false);
        g.drawString(font, tr("window_end"), winEndBox.getX(), winEndBox.getY() - 10, BRASS_LIGHT, false);
        g.drawString(font, font.plainSubstrByWidth(tr("zone_label").getString(), zoneBox.getWidth()),
                zoneBox.getX(), zoneBox.getY() - 10, TEXT_MUTED, false);

        g.drawString(font, font.plainSubstrByWidth(tr("max_online_label").getString(), maxOnlineBox.getWidth() + 40),
                maxOnlineBox.getX(), maxOnlineBox.getY() - 10, BRASS_LIGHT, false);

        g.drawString(font, font.plainSubstrByWidth(tr("batch_mib_label").getString(), batchMiBBox.getWidth()),
                batchMiBBox.getX(), batchMiBBox.getY() - 10, TEXT_MUTED, false);
        g.drawString(font, font.plainSubstrByWidth(tr("bw_label").getString(), bwLimitBox.getWidth()),
                bwLimitBox.getX(), bwLimitBox.getY() - 10, TEXT_MUTED, false);

        g.drawString(font, tr("pwd_label"), newPasswordBox.getX(), newPasswordBox.getY() - 10, BRASS_LIGHT, false);
        if (coldShown != null) {
            Component badge = tr(coldShown.passwordConfigured() ? "pwd_set_badge" : "pwd_unset_badge");
            int badgeColor = coldShown.passwordConfigured() ? TEAL : WARN;
            g.drawString(font, badge, pwdClearBtn.getX(), pwdClearBtn.getY() - 10, badgeColor, false);
        }

        // Status / gate line above bottom buttons
        int statusY = top + 190;
        Component line;
        int color = TEXT_MUTED;
        if (!ReplayHistoryClient.supported()) {
            line = tr("connect");
        } else if (!ReplayHistoryClient.canManageColdArchive() || coldShown == null) {
            line = tr(pending() ? "loading" : "cold_unsupported");
        } else if (coldPending()) {
            line = tr("loading");
        } else if (!coldShown.editable()) {
            line = tr("admin");
        } else if (buildColdUpdateOrNull() == null) {
            line = tr("cold_invalid");
            color = WARN;
        } else if (coldSavedHint) {
            line = tr("cold_saved");
            color = TEAL;
        } else if (!coldShown.lastError().isEmpty()) {
            line = Component.literal("⚠ " + coldShown.lastError());
            color = RUBY;
        } else {
            Component gateDesc = tr("gate_" + Math.max(0, Math.min(7, coldShown.gateStateCode())));
            Component summary = tr("transfer_summary",
                    coldShown.effectivePort() > 0 ? coldShown.effectivePort() : "-",
                    coldShown.totalTransferredRounds(),
                    formatHumanBytes(coldShown.totalTransferredBytes()));
            line = tr("gate_prefix").copy().append(gateDesc).append(" · ").append(summary);
            color = coldShown.gateStateCode() == 0 ? TEAL : (coldShown.gateStateCode() == 7 ? COLD_BLUE : CHAMPAGNE);
        }
        String text = font.plainSubstrByWidth(line.getString(), innerW);
        g.drawString(font, text, innerX, statusY, color, false);
        if (mx >= innerX && mx < innerX + innerW && my >= statusY - 1 && my < statusY + 11 && font.width(line) > innerW) {
            g.renderTooltip(font, line, mx, my);
        }
    }

    private static void drawBar(GuiGraphics g, int x, int y, int w, int h, double ratio, int fillColor) {
        drawSegmentedBar(g, x, y, w, h, ratio, ratio, fillColor, fillColor);
    }

    private static void drawSegmentedBar(GuiGraphics g, int x, int y, int w, int h,
                                         double primaryRatio, double totalRatio, int primaryColor, int secondaryColor) {
        g.fill(x, y, x + w, y + h, 0xFF1A2748);
        g.renderOutline(x - 1, y - 1, w + 2, h + 2, 0x708A6A35);
        int primaryW = (int) Math.round(w * Math.clamp(primaryRatio, 0.0, 1.0));
        int totalW = (int) Math.round(w * Math.clamp(totalRatio, 0.0, 1.0));
        if (primaryW > 0) {
            g.fill(x, y, x + primaryW, y + h, primaryColor);
        }
        if (totalW > primaryW) {
            g.fill(x + primaryW, y, x + totalW, y + h, secondaryColor);
        }
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.setScreen(parent); }
}

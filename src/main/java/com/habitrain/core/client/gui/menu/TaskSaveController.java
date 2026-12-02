package com.habitrain.core.client.gui.menu;

import com.habitrain.core.api.TaskDefinition;
import com.habitrain.core.config.ConfigManager;
import com.habitrain.core.config.ConfigSaveResult;
import com.habitrain.core.config.TaskConfigEntry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

public class TaskSaveController {
    private final TaskDefinition def;
    private final TaskConfigEntry cfg;
    private final boolean remoteEditable;
    private final ConfigUpdateContext.Session updateSession;
    private String validationError;

    public TaskSaveController(TaskDefinition def, TaskConfigEntry cfg, boolean remoteEditable) {
        this(def, cfg, remoteEditable, ConfigUpdateContext.current());
    }

    public TaskSaveController(TaskDefinition def, TaskConfigEntry cfg, boolean remoteEditable,
                              ConfigUpdateContext.Session updateSession) {
        this.def = def;
        this.cfg = cfg;
        this.remoteEditable = remoteEditable;
        this.updateSession = updateSession == null ? ConfigUpdateContext.current() : updateSession;
    }

    public boolean syncFields(EditBox goldField, EditBox emotionField, EditBox weightField, EditBox mapField) {
        try {
            var candidate = com.habitrain.core.config.TaskNumericDraft.parse(goldField.getValue(), emotionField.getValue(), weightField.getValue());
            var maps = TaskMapFilterEditor.parseMapList(mapField != null ? mapField.getValue() : "");
            candidate.apply(cfg);
            cfg.enabledMaps = maps;
            validationError = null;
            return true;
        } catch (IllegalArgumentException error) {
            validationError = error.getMessage();
            showMessage("§c" + validationError + "，未保存");
            return false;
        }
    }

    public ConfigSaveResult syncAndSaveResult(EditBox goldField, EditBox emotionField, EditBox weightField, EditBox mapField) {
        if (!canEditNow()) return ConfigSaveResult.failed("无权限修改配置");
        if (!syncFields(goldField, emotionField, weightField, mapField)) {
            return ConfigSaveResult.failed(validationError != null ? validationError : "输入无效");
        }
        return saveCurrentResult();
    }

    public boolean syncAndSave(EditBox goldField, EditBox emotionField, EditBox weightField, EditBox mapField) {
        return syncAndSaveResult(goldField, emotionField, weightField, mapField).successful();
    }

    public void resetDefault() {
        if (!canEditNow()) return;
        validationError = null;
        cfg.enabled = true;
        cfg.enabledMaps.clear();
        cfg.mapFilterMode = 0;
        cfg.hasInstinctColor = false;
        cfg.instinctColorFromLegacyJson = false;
        cfg.instinctColor = def.getInstinctColorRGB();
        cfg.outlineWidth = 4.0f;
        cfg.hasGoldReward = false;
        cfg.goldReward = 0;
        cfg.hasEmotionReward = false;
        cfg.emotionReward = 0f;
        cfg.hasRefreshWeight = false;
        cfg.refreshWeight = 0f;
        saveCurrentResult();
    }

    public ConfigSaveResult saveCurrentResult() {
        if (!canEditNow()) return ConfigSaveResult.failed("无权限修改配置");
        ConfigUpdateContext.activate(updateSession);
        ConfigManager.getInstance().setTaskConfig(def.getFullId(), cfg);
        com.habitrain.core.client.InstinctColorHelper.markDirty();
        var result = ConfigManager.getInstance().save(updateSession.scope(), updateSession.sceneMapKey());
        com.habitrain.core.client.config.ClientConfigSubmission.show(result);
        return result;
    }

    public boolean saveCurrent() {
        return saveCurrentResult().successful();
    }

    private boolean canEditNow() {
        if (remoteEditable && MenuPermissions.canEditRemoteConfigs(updateSession.scope())) return true;
        MenuPermissions.showDeniedMessage();
        return false;
    }

    public static void showMessage(String msg) {
        var p = Minecraft.getInstance().player;
        if (p != null) p.displayClientMessage(Component.literal(msg), true);
    }
}

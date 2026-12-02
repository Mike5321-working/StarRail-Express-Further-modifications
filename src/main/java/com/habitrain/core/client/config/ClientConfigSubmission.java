package com.habitrain.core.client.config;

import com.google.gson.*;
import com.habitrain.core.config.*;
import com.habitrain.core.network.*;
import com.habitrain.core.client.gui.menu.ConfigUpdateContext;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.api.Environment;
import net.fabricmc.api.EnvType;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Environment(EnvType.CLIENT)
public final class ClientConfigSubmission {
    private static final long TIMEOUT_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
    private static String pendingId;
    private static String submittedJson;
    private static long startedAt;
    private static java.util.function.Consumer<ConfigSaveResult> completion;
    private ClientConfigSubmission() {}

    /** Reusable handler wired into {@link ConfigManager} preserving explicit scope & scene map key. */
    public static ConfigManager.ClientSaveHandler handler() {
        return new ConfigManager.ClientSaveHandler() {
            @Override
            public ConfigSaveResult submit(String baseJson, String draftJson, long baseRevision) {
                return ClientConfigSubmission.submit(baseJson, draftJson, baseRevision, null, null);
            }

            @Override
            public ConfigSaveResult submit(String baseJson, String draftJson, long baseRevision,
                                           @Nullable ConfigUpdateScope scope, @Nullable String sceneMapKey) {
                return ClientConfigSubmission.submit(baseJson, draftJson, baseRevision, scope, sceneMapKey);
            }
        };
    }

    public static void init() {
        ClientPlayNetworking.registerGlobalReceiver(ConfigResultPayload.TYPE, (result, context) -> {
            var expected = context.player().connection;
            context.client().execute(() -> {
                if (com.habitrain.core.client.ClientConnectionSession.isCurrent(expected)
                        && context.client().getConnection() == expected && expected.getConnection().isConnected()) accept(result);
            });
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (pendingId != null && System.nanoTime() - startedAt >= TIMEOUT_NANOS) {
                finish(ConfigSaveResult.failed("服务器未确认保存，草稿已保留，请稍后重试"));
            }
        });
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->
                finish(ConfigSaveResult.failed("连接已断开，草稿未确认保存")));
    }

    public static ConfigSaveResult submit(String baseJson, String draftJson, long baseRevision) {
        return submit(baseJson, draftJson, baseRevision, null, null);
    }

    public static ConfigSaveResult submit(String baseJson, String draftJson, long baseRevision,
                                          @Nullable ConfigUpdateScope explicitScope,
                                          @Nullable String explicitSceneMapKey) {
        if (pendingId != null) {
            return ConfigSaveResult.busy("正在等待上一项服务器配置确认，请稍后再次保存");
        }
        if (Minecraft.getInstance().getConnection() == null) return ConfigSaveResult.failed("连接已断开，草稿未提交");
        if (baseRevision < 0 || !ClientPlayNetworking.canSend(ConfigUpdatePayload.TYPE)) return ConfigSaveResult.failed("服务器不支持配置确认协议，请使用配套版本");
        try {
            ConfigUpdateScope scope = explicitScope != null ? explicitScope : ConfigUpdateContext.currentScope();
            String sceneMap = explicitSceneMapKey != null ? explicitSceneMapKey.trim() : ConfigUpdateContext.currentSceneMapKey();
            WirePreparation prep = prepareWireRequest(baseJson, draftJson, baseRevision, scope, sceneMap);
            if (prep.immediateResult() != null) return prep.immediateResult();
            pendingId = prep.requestId(); submittedJson = draftJson; startedAt = System.nanoTime();
            try { ClientPlayNetworking.send(new ConfigUpdatePayload(prep.wireJson())); }
            catch (RuntimeException error) { clear(); return ConfigSaveResult.failed("配置提交失败：" + error.getMessage()); }
            return new ConfigSaveResult(ConfigSaveResult.Status.SUBMITTING, "正在提交服务器配置");
        } catch (RuntimeException error) { return ConfigSaveResult.failed("配置输入无效：" + error.getMessage()); }
    }

    public record WirePreparation(@Nullable String requestId, @Nullable String wireJson,
                                  @Nullable ConfigSaveResult immediateResult) {}

    /** Builds the scoped patch wire payload without depending on Minecraft networking. */
    public static WirePreparation prepareWireRequest(String baseJson, String draftJson, long baseRevision,
                                                     @Nullable ConfigUpdateScope explicitScope,
                                                     @Nullable String explicitSceneMapKey) {
        ConfigUpdateScope scope = explicitScope != null ? explicitScope : ConfigUpdateContext.currentScope();
        String sceneMap = explicitSceneMapKey != null ? explicitSceneMapKey.trim() : ConfigUpdateContext.currentSceneMapKey();
        JsonObject patch = ConfigPatch.filtered(
                ConfigPatch.diff(JsonParser.parseString(baseJson).getAsJsonObject(),
                        JsonParser.parseString(draftJson).getAsJsonObject()),
                scope, sceneMap);
        if (ConfigPatch.empty(patch) && scope != ConfigUpdateScope.ADMIN_SCENE_TOOL && scope != ConfigUpdateScope.FULL_MOD_MENU) {
            return new WirePreparation(null, null, ConfigSaveResult.unchanged());
        }
        JsonObject request = new JsonObject();
        String id = UUID.randomUUID().toString();
        request.addProperty("protocol", ConfigPatch.PROTOCOL);
        request.addProperty("requestId", id);
        request.addProperty("baseRevision", baseRevision);
        request.add("patch", patch);
        String wire = ConfigUpdateScope.attachToConfigJson(request.toString(), scope, sceneMap);
        if (wire.getBytes(StandardCharsets.UTF_8).length > ConfigPatch.MAX_BYTES) {
            return new WirePreparation(null, null, ConfigSaveResult.failed("本次修改超过网络大小限制，请分次保存"));
        }
        return new WirePreparation(id, wire, null);
    }

    private static void accept(ConfigResultPayload result) {
        if (!java.util.Objects.equals(pendingId, result.requestId())) return;
        String submitted = submittedJson;
        boolean success = result.status() == ConfigSaveResult.Status.SAVED || result.status() == ConfigSaveResult.Status.NO_CHANGE;
        ConfigManager.getInstance().acknowledgeClient(result.authoritativeJson(), result.revision(), success, submitted);
        if (result.status() == ConfigSaveResult.Status.CONFLICT) ConfigManager.getInstance().markClientConfigConflict();
        finish(new ConfigSaveResult(result.status(), result.message()));
    }
    public static boolean isPending() { return pendingId != null; }

    /** Register only after initiating a new submission on the client thread. */
    public static void onCompletion(java.util.function.Consumer<ConfigSaveResult> callback) {
        if (pendingId == null || completion != null) throw new IllegalStateException("No available configuration submission");
        completion = java.util.Objects.requireNonNull(callback);
    }

    private static void finish(ConfigSaveResult result) {
        var callback = completion;
        boolean hadPending = pendingId != null;
        clear();
        if (hadPending) show(result);
        if (callback != null) callback.accept(result);
    }

    public static void clear() { pendingId = null; submittedJson = null; startedAt = 0; completion = null; }
    public static void show(ConfigSaveResult result) {
        var player = Minecraft.getInstance().player;
        if (player != null) {
            String color = result.successful() ? "§a"
                    : (result.status() == ConfigSaveResult.Status.SUBMITTING || result.status() == ConfigSaveResult.Status.BUSY)
                    ? "§e" : "§c";
            player.displayClientMessage(Component.literal(color + result.message()), true);
        }
    }
}

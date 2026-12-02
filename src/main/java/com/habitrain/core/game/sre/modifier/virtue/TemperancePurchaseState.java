package com.habitrain.core.game.sre.modifier.virtue;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 节制：每玩家 entryKey → 上次成交的节制基础价。局终 / 修饰符移除时清空。
 *
 * <p>服务端状态与客户端同步副本分离保存，避免集成服同 JVM 下客户端断开连接误清服务端状态。
 */
public final class TemperancePurchaseState {
    private TemperancePurchaseState() {}

    /** Server authoritative: playerUUID → (entryKey → last tempered base price). */
    private static final Map<UUID, Map<String, Integer>> SERVER_LAST_PRICE = new ConcurrentHashMap<>();

    /** Client synced copy for the local player: entryKey → last tempered base price. */
    private static volatile Map<String, Integer> clientLastPrice = Map.of();

    public static Integer getLastPrice(UUID player, String entryKey) {
        if (player == null || entryKey == null) return null;
        Map<String, Integer> map = SERVER_LAST_PRICE.get(player);
        if (map == null) return null;
        return map.get(entryKey);
    }

    public static Map<String, Integer> snapshotPlayer(UUID player) {
        if (player == null) return Map.of();
        Map<String, Integer> map = SERVER_LAST_PRICE.get(player);
        if (map == null || map.isEmpty()) return Map.of();
        return Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }

    public static void recordPurchase(UUID player, String entryKey, int temperedBase) {
        if (player == null || entryKey == null || temperedBase < 0) return;
        SERVER_LAST_PRICE.computeIfAbsent(player, k -> new ConcurrentHashMap<>()).put(entryKey, temperedBase);
    }

    public static void clearPlayer(UUID player) {
        if (player != null) {
            SERVER_LAST_PRICE.remove(player);
        }
    }

    public static void clearAll() {
        SERVER_LAST_PRICE.clear();
    }

    public static Integer getClientLastPrice(String entryKey) {
        if (entryKey == null) return null;
        return clientLastPrice.get(entryKey);
    }

    public static void replaceClientState(Map<String, Integer> entries) {
        if (entries == null || entries.isEmpty()) {
            clientLastPrice = Map.of();
            return;
        }
        Map<String, Integer> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : entries.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && e.getValue() >= 0) {
                copy.put(e.getKey(), e.getValue());
            }
        }
        clientLastPrice = copy.isEmpty() ? Map.of() : Collections.unmodifiableMap(copy);
    }

    public static void clearClientState() {
        clientLastPrice = Map.of();
    }
}

package com.habitrain.core.game.sre.modifier.virtue;

import com.habitrain.core.network.TemperanceStateSyncPayload;
import io.netty.buffer.Unpooled;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for #32 (Temperance pre-onBuy quote capture, entry-level isolation,
 * failed buy non-mutation, and client-server state sync isolation).
 */
class TemperanceVirtueTest {

    @AfterEach
    void tearDown() {
        TemperancePurchaseState.clearAll();
        TemperancePurchaseState.clearClientState();
    }

    @Test
    void firstBuyRecordsCapturedPreOnBuyTemperedBaseAndDecaysAccuratelyAcrossConsecutiveBuys() {
        UUID player = UUID.randomUUID();
        ResourceLocation knifeId = ResourceLocation.parse("starrailexpress:knife");
        String knifeKey = TemperanceVirtue.entryKeyOf(knifeId, 100, "WEAPON", "MONEY", 1.0D);

        // 1st buy: no prior record -> captured pre-onBuy temperedBase is 100 (even if onBuy increments DynamicShop count!)
        int firstQuote = TemperanceVirtue.computeTemperedBase(100, TemperancePurchaseState.getLastPrice(player, knifeKey));
        assertEquals(100, firstQuote);
        TemperancePurchaseState.recordPurchase(player, knifeKey, firstQuote);

        // 2nd buy: decays once from 100 -> 90 (NOT prematurely decayed twice to 81!)
        int secondQuote = TemperanceVirtue.computeTemperedBase(100, TemperancePurchaseState.getLastPrice(player, knifeKey));
        assertEquals(90, secondQuote);
        TemperancePurchaseState.recordPurchase(player, knifeKey, secondQuote);

        // 3rd buy: decays from 90 -> 81
        int thirdQuote = TemperanceVirtue.computeTemperedBase(100, TemperancePurchaseState.getLastPrice(player, knifeKey));
        assertEquals(81, thirdQuote);

        // Repeated buys eventually clamp at floor (50% of base = 50)
        int price = thirdQuote;
        for (int i = 0; i < 20; i++) {
            TemperancePurchaseState.recordPurchase(player, knifeKey, price);
            price = TemperanceVirtue.computeTemperedBase(100, TemperancePurchaseState.getLastPrice(player, knifeKey));
        }
        assertEquals(50, price);
    }

    @Test
    void failedBuyLeavesStateUntouchedAndSameItemDifferentEntriesStayIndependent() {
        UUID player = UUID.randomUUID();
        ResourceLocation itemId = ResourceLocation.parse("test:dagger");
        String cheapEntry = TemperanceVirtue.entryKeyOf(itemId, 100, "WEAPON", "MONEY", 1.0D);
        String premiumEntry = TemperanceVirtue.entryKeyOf(itemId, 200, "WEAPON", "MONEY", 1.0D);
        String tokenEntry = TemperanceVirtue.entryKeyOf(itemId, 100, "WEAPON", "MINIGAME_TOKEN", 1.0D);

        assertNotEquals(cheapEntry, premiumEntry);
        assertNotEquals(cheapEntry, tokenEntry);

        // Failed buy: quote computed (100), but purchase fails -> nothing recorded
        assertEquals(100, TemperanceVirtue.computeTemperedBase(100, TemperancePurchaseState.getLastPrice(player, cheapEntry)));
        assertNull(TemperancePurchaseState.getLastPrice(player, cheapEntry));

        // Successful buy of cheapEntry only discounts cheapEntry, NOT premiumEntry or tokenEntry
        TemperancePurchaseState.recordPurchase(player, cheapEntry, 100);
        assertEquals(90, TemperanceVirtue.computeTemperedBase(100, TemperancePurchaseState.getLastPrice(player, cheapEntry)));
        assertEquals(200, TemperanceVirtue.computeTemperedBase(200, TemperancePurchaseState.getLastPrice(player, premiumEntry)));
        assertEquals(100, TemperanceVirtue.computeTemperedBase(100, TemperancePurchaseState.getLastPrice(player, tokenEntry)));
    }

    @Test
    void syncPayloadRoundTripsAndClientClearDoesNotTouchServerState() {
        UUID player = UUID.randomUUID();
        String keyA = TemperanceVirtue.entryKeyOf(ResourceLocation.parse("test:item_a"), 120, "TOOL", "MONEY", 1.0D);
        String keyB = TemperanceVirtue.entryKeyOf(ResourceLocation.parse("test:item_b"), 80, "TOOL", "MONEY", 2.0D);
        TemperancePurchaseState.recordPurchase(player, keyA, 120);
        TemperancePurchaseState.recordPurchase(player, keyB, 72);

        Map<String, Integer> snapshot = TemperancePurchaseState.snapshotPlayer(player);
        TemperanceStateSyncPayload outbound = new TemperanceStateSyncPayload(snapshot);

        var buf = Unpooled.buffer();
        try {
            TemperanceStateSyncPayload.CODEC.encode(buf, outbound);
            TemperanceStateSyncPayload inbound = TemperanceStateSyncPayload.CODEC.decode(buf);
            assertEquals(snapshot, inbound.lastPrices());

            // Client applies synced state and matches server quote exactly
            TemperancePurchaseState.replaceClientState(inbound.lastPrices());
            assertEquals(108, TemperanceVirtue.computeTemperedBase(120, TemperancePurchaseState.getClientLastPrice(keyA)));
            assertEquals(64, TemperanceVirtue.computeTemperedBase(80, TemperancePurchaseState.getClientLastPrice(keyB)));

            // Client disconnect clears ONLY client state, preserving server state (singleplayer isolation)
            TemperancePurchaseState.clearClientState();
            assertNull(TemperancePurchaseState.getClientLastPrice(keyA));
            assertEquals(120, TemperancePurchaseState.getLastPrice(player, keyA));
            assertEquals(72, TemperancePurchaseState.getLastPrice(player, keyB));
        } finally {
            buf.release();
        }
    }
}

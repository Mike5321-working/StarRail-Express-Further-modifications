package com.habitrain.core.game.sre.role.sins.item;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GreedPouchItemTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void holds32UnstackableItemsAndReturnsTheirComponents() {
        ItemStack pouch = GreedPouchItem.createBoundPouch(null);
        for (int i = 0; i < 32; i++) {
            ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
            sword.set(DataComponents.CUSTOM_NAME, Component.literal("Sword " + i));
            assertEquals(1, GreedPouchItem.insert(pouch, sword));
            assertTrue(sword.isEmpty());
        }
        ItemStack extra = new ItemStack(Items.DIAMOND_SWORD);
        assertEquals(0, GreedPouchItem.insert(pouch, extra));
        assertEquals(1, extra.getCount());
        for (int i = 31; i >= 0; i--) {
            assertEquals("Sword " + i, GreedPouchItem.removeFirst(pouch).getHoverName().getString());
        }
        assertEquals(0, GreedPouchItem.storedCount(pouch));
        assertTrue(GreedPouchItem.removeFirst(pouch).isEmpty());
    }

    @Test
    void stackedItemsUseOnePositionPerItemAndOverflowStaysOutside() {
        ItemStack pouch = GreedPouchItem.createBoundPouch(null);
        ItemStack diamonds = new ItemStack(Items.DIAMOND, 64);
        assertEquals(32, GreedPouchItem.insert(pouch, diamonds));
        assertEquals(32, diamonds.getCount());
        assertEquals(32, GreedPouchItem.storedCount(pouch));
        assertEquals(1, GreedPouchItem.removeFirst(pouch).getCount());
        assertEquals(1, GreedPouchItem.insert(pouch, diamonds));
        assertEquals(31, diamonds.getCount());
    }

    @Test
    void sameRoundReconnectAdoptsIntactPouchPreservingComponentsAndDropsStaleOrDuplicatePouches() throws Exception {
        var registries = net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(
                net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        var player = (net.minecraft.client.player.RemotePlayer) unsafe.allocateInstance(
                net.minecraft.client.player.RemotePlayer.class);
        player.setUUID(java.util.UUID.randomUUID());
        var invField = java.util.Arrays.stream(net.minecraft.world.entity.player.Player.class.getDeclaredFields())
                .filter(f -> f.getType() == net.minecraft.world.entity.player.Inventory.class).findFirst().orElseThrow();
        invField.setAccessible(true);
        var inv = new net.minecraft.world.entity.player.Inventory(player);
        invField.set(player, inv);

        String currentRound = "round-greed-current";
        String staleRound = "round-greed-old";

        // Slot 0: stale pouch from earlier round -> must be stripped on reconnect
        ItemStack stalePouch = GreedPouchItem.createBoundPouch(player, staleRound);
        GreedPouchItem.insert(stalePouch, new ItemStack(Items.STICK));
        inv.setItem(0, stalePouch);

        // Slot 1: real current-round pouch holding items with custom DataComponents & exact counts
        ItemStack currentPouch = GreedPouchItem.createBoundPouch(player, currentRound);
        ItemStack namedSword = new ItemStack(Items.DIAMOND_SWORD);
        namedSword.set(DataComponents.CUSTOM_NAME, Component.literal("Heirloom Blade"));
        ItemStack gemStack = new ItemStack(Items.EMERALD, 3);
        gemStack.set(DataComponents.CUSTOM_NAME, Component.literal("Marked Emerald"));
        assertEquals(1, GreedPouchItem.insert(currentPouch, namedSword));
        assertEquals(3, GreedPouchItem.insert(currentPouch, gemStack));
        GreedPouchItem.setCustomDataBackup(currentPouch,
                java.util.List.of(new ItemStack(Items.DIAMOND_SWORD), new ItemStack(Items.EMERALD)), registries);
        inv.setItem(1, currentPouch);

        // Slot 2: duplicate current-round pouch -> must be merged and removed
        ItemStack dupPouch = GreedPouchItem.createBoundPouch(player, currentRound);
        ItemStack gold = new ItemStack(Items.GOLD_INGOT);
        gold.set(DataComponents.CUSTOM_NAME, Component.literal("Dup Ingot"));
        assertEquals(1, GreedPouchItem.insert(dupPouch, gold));
        inv.setItem(2, dupPouch);

        try {
            var reconciled = com.habitrain.core.game.sre.role.sins.component.GreedReconnectStore.reconcileOnReconnect(
                    player, registries, net.minecraft.world.level.Level.OVERWORLD, currentRound, 5);
            assertTrue(reconciled.restored());
            assertFalse(reconciled.needsNewPouch());

            assertTrue(inv.getItem(0).isEmpty(), "stale pouch from previous round must be removed");
            assertTrue(inv.getItem(2).isEmpty(), "duplicate same-round pouch must be collapsed");
            ItemStack adopted = inv.getItem(1);
            assertTrue(GreedPouchItem.isBoundPouchForRound(player, adopted, currentRound));
            assertEquals(5, GreedPouchItem.storedCount(adopted),
                    "all physical items (1 sword + 3 emeralds + 1 merged gold) must remain extractable");
            assertEquals(3, reconciled.collectedTypeIds().size(), "collected distinct kinds must match adopted pouch");

            // Extract every item and verify custom DataComponents survived intact
            java.util.List<String> extractedNames = new java.util.ArrayList<>();
            while (GreedPouchItem.storedCount(adopted) > 0) {
                ItemStack out = GreedPouchItem.removeFirst(adopted);
                extractedNames.add(out.getHoverName().getString());
            }
            assertEquals(5, extractedNames.size());
            assertTrue(extractedNames.contains("Heirloom Blade"));
            assertTrue(extractedNames.contains("Dup Ingot"));
            assertEquals(3, extractedNames.stream().filter("Marked Emerald"::equals).count());
        } finally {
            com.habitrain.core.game.sre.role.sins.component.GreedReconnectStore.clearAll();
        }
    }
}

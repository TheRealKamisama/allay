package dev.allay.actor;

import dev.allay.bridge.RpcException;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/** Inventory helpers shared by tasks. Inventory indices: 0-8 hotbar, 9-35 main. */
public final class Inv {
    private Inv() {}

    /** Whether the main inventory has room for the whole stack (an empty slot or room on a matching stack). */
    public static boolean fits(Player p, ItemStack stack) {
        int need = stack.getCount();
        for (int i = 0; i < 36 && need > 0; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.isEmpty()) return true;
            if (ItemStack.isSameItemSameComponents(s, stack)) need -= s.getMaxStackSize() - s.getCount();
        }
        return need <= 0;
    }

    /** Whether the stack merges into stacks already in the inventory, without needing an empty slot. */
    public static boolean fitsWithoutNewSlot(Player p, ItemStack stack) {
        int need = stack.getCount();
        for (int i = 0; i < 36 && need > 0; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (!s.isEmpty() && ItemStack.isSameItemSameComponents(s, stack)) need -= s.getMaxStackSize() - s.getCount();
        }
        return need <= 0;
    }

    /** First matching inventory index, hotbar first; -1 if none. */
    public static int find(Player p, Predicate<ItemStack> match) {
        Inventory inv = p.getInventory();
        if (match.test(inv.getSelected())) return inv.selected;
        for (int i = 0; i < 36; i++) if (match.test(inv.getItem(i))) return i;
        return -1;
    }

    /** Puts inventory slot {@code index} into the main hand (selecting or swapping into the hotbar). */
    public static void toHand(Actor a, int index) {
        Player p = a.player();
        if (index < 0 || index > 35) throw RpcException.invalidParams("inventory index must be 0..35");
        if (index < 9) {
            if (p.getInventory().selected != index) a.selectHotbar(index);
            return;
        }
        if (p.containerMenu != p.inventoryMenu) a.closeMenu();
        int target = p.getInventory().selected;
        for (int i = 0; i < 9; i++) {
            if (p.getInventory().getItem(i).isEmpty()) {
                target = i;
                break;
            }
        }
        // InventoryMenu: slots 9..35 are main inventory, the SWAP button is the hotbar index.
        a.clickSlot(index, target, ClickType.SWAP);
        if (p.getInventory().selected != target) a.selectHotbar(target);
    }

    /**
     * Empties the main hand like a player would: select an empty hotbar slot, move a hotbar stack into a free inventory
     * slot, or top up other stacks of the same item with it. Returns false when the inventory is full.
     */
    public static boolean emptyHand(Actor a) {
        Player p = a.player();
        if (p.getMainHandItem().isEmpty()) return true;
        for (int i = 0; i < 9; i++) {
            if (p.getInventory().getItem(i).isEmpty()) {
                a.selectHotbar(i);
                return true;
            }
        }
        // No empty hotbar slot: move a hotbar stack into the main inventory and select that slot. Not the selected
        // slot first: a pack refused swapping the held item on the server, after the client had already predicted it.
        int free = -1;
        for (int i = 9; i < 36 && free < 0; i++) if (p.getInventory().getItem(i).isEmpty()) free = i;
        if (free < 0) return mergeAway(a);
        if (p.containerMenu != p.inventoryMenu) a.closeMenu();
        int sel = p.getInventory().selected;
        for (int k = 1; k <= 9; k++) {
            int h = (sel + k) % 9;
            a.clickSlot(free, h, ClickType.SWAP);
            if (p.getInventory().getItem(h).isEmpty()) {
                if (h != p.getInventory().selected) a.selectHotbar(h);
                return true;
            }
        }
        return false;
    }

    /** Frees a hotbar slot by spreading its stack over other stacks of the same item; false when none has the room for it. */
    private static boolean mergeAway(Actor a) {
        Player p = a.player();
        Inventory inv = p.getInventory();
        for (int k = 0; k < 9; k++) {
            int h = (inv.selected + k) % 9;
            ItemStack st = inv.getItem(h);
            int room = 0;
            for (int i = 0; i < 36; i++) {
                ItemStack o = inv.getItem(i);
                if (i != h && ItemStack.isSameItemSameComponents(o, st)) room += o.getMaxStackSize() - o.getCount();
            }
            if (room < st.getCount()) continue;
            if (p.containerMenu != p.inventoryMenu) a.closeMenu();
            a.clickSlot(36 + h, 0, ClickType.PICKUP);
            for (int i = 0; i < 36 && !p.inventoryMenu.getCarried().isEmpty(); i++) {
                ItemStack o = inv.getItem(i);
                if (i == h || !ItemStack.isSameItemSameComponents(o, p.inventoryMenu.getCarried()) || o.getCount() >= o.getMaxStackSize()) continue;
                a.clickSlot(i < 9 ? 36 + i : i, 0, ClickType.PICKUP);
            }
            if (!p.inventoryMenu.getCarried().isEmpty()) {
                a.clickSlot(36 + h, 0, ClickType.PICKUP);
                return false;
            }
            if (h != inv.selected) a.selectHotbar(h);
            return true;
        }
        return false;
    }

    /**
     * Best tool for a block: the fastest item that is correct for its drops. Returns -1 when no item beats the bare
     * hand, or -2 when the block needs a tool to drop anything and the inventory has none.
     */
    public static int bestTool(Player p, BlockState state) {
        // Hammers (FTB, Ex Deorum ...) crush what they mine (dirt to sand, cobblestone to gravel): only when no other
        // tool is right. An agent that wants the crushed drop names the hammer itself (action_mine tool=...).
        int best = bestTool(p, state, false);
        return best == -2 ? bestTool(p, state, true) : best;
    }

    /** A tool that changes what blocks drop: tagged as a hammer (#ftbstuff:hammers, #c:tools/hammers ...). */
    public static boolean crushes(ItemStack s) {
        return s.getTags().anyMatch(t -> t.location().getPath().endsWith("hammers"));
    }

    private static int bestTool(Player p, BlockState state, boolean allowHammers) {
        Inventory inv = p.getInventory();
        boolean needsTool = state.requiresCorrectToolForDrops();
        int best = -1;
        float bestSpeed = 1.0f;
        boolean bestCorrect = !needsTool;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            // About to break? Keep tools alive.
            if (s.isDamageableItem() && s.getMaxDamage() - s.getDamageValue() <= 2) continue;
            if (!allowHammers && crushes(s)) continue;
            float speed = s.getDestroySpeed(state);
            boolean correct = !needsTool || s.isCorrectToolForDrops(state);
            // A correct tool always beats an incorrect one; otherwise faster wins. Items no faster than a hand never count.
            boolean better = (correct && !bestCorrect) || (correct == bestCorrect && speed > bestSpeed);
            if (better && (speed > 1.0f || (correct && !bestCorrect))) {
                best = i;
                bestSpeed = speed;
                bestCorrect = correct;
            }
        }
        if (needsTool && !bestCorrect) return -2;
        return best;
    }

    /** Snapshot of item counts, for reporting what an action collected/consumed. */
    public static Map<String, Integer> counts(Player p) {
        Map<String, Integer> m = new HashMap<>();
        Inventory inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty()) m.merge(BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), s.getCount(), Integer::sum);
        }
        return m;
    }

    public static com.google.gson.JsonObject diff(Map<String, Integer> before, Map<String, Integer> after) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        java.util.Set<String> keys = new java.util.TreeSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (String k : keys) {
            int d = after.getOrDefault(k, 0) - before.getOrDefault(k, 0);
            if (d != 0) o.addProperty(k, d);
        }
        return o;
    }
}

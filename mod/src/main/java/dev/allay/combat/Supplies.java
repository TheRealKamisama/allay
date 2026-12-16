package dev.allay.combat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.api.Ser;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PotionItem;
import net.minecraft.world.item.ThrowablePotionItem;
import net.minecraft.world.item.alchemy.PotionContents;

/** Healing, shields and armour: what the inventory has for a fight, and putting it on. */
public final class Supplies {
    private Supplies() {}

    static final int OFFHAND = 40;

    /** Slot of something that heals at once or within seconds (golden apple, potion of healing or regeneration), or -1. */
    static int quickHeal(Player p) {
        int best = -1;
        double bestRank = 0;
        for (int i = 0; i < 36; i++) {
            double r = healRank(p, p.getInventory().getItem(i));
            if (r > bestRank) {
                bestRank = r;
                best = i;
            }
        }
        return best;
    }

    private static double healRank(Player p, ItemStack s) {
        if (s.isEmpty()) return 0;
        if (s.getItem() instanceof PotionItem && !(s.getItem() instanceof ThrowablePotionItem)) {
            double r = 0;
            for (var e : s.getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY).getAllEffects()) {
                if (e.getEffect().value().getCategory() == MobEffectCategory.HARMFUL) return 0;
                if (e.is(MobEffects.HEAL)) r += 5;
                if (e.is(MobEffects.REGENERATION)) r += 2;
            }
            return r;
        }
        FoodProperties f = s.getFoodProperties(p);
        if (f == null || !(f.canAlwaysEat() || p.getFoodData().needsFood())) return 0;
        double r = 0;
        for (var e : f.effects()) {
            if (e.effect().getEffect().value().getCategory() == MobEffectCategory.HARMFUL) return 0;
            if (e.effect().is(MobEffects.REGENERATION) || e.effect().is(MobEffects.HEAL)) r = 3;
        }
        // The enchanted golden apple only when there is nothing else: it is irreplaceable.
        return s.is(Items.ENCHANTED_GOLDEN_APPLE) ? 1 : r;
    }

    /** Slot of plain food, the most filling first, or -1. Keeps golden apples and anything with a bad effect. */
    static int food(Player p) {
        int best = -1;
        double bestValue = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getItem(i);
            FoodProperties f = s.isEmpty() ? null : s.getFoodProperties(p);
            if (f == null || !f.effects().isEmpty() || s.is(Items.CHORUS_FRUIT)) continue;
            double v = f.nutrition() + f.saturation();
            if (v > bestValue) {
                bestValue = v;
                best = i;
            }
        }
        return best;
    }

    /** Puts an inventory stack (0-35) into the off hand, swapping with what is there. */
    private static void toOffhand(Actor a, int index) {
        Player p = a.player();
        if (p.containerMenu != p.inventoryMenu) a.closeMenu();
        a.clickSlot(index < 9 ? 36 + index : index, OFFHAND, ClickType.SWAP);
    }

    /** A shield in the off hand, taken from the inventory if the hand is free. Null when there is none. */
    static ItemStack shield(Actor a, boolean equip) {
        Player p = a.player();
        ItemStack off = p.getOffhandItem();
        if (Weapons.isShield(off)) return off;
        if (!equip || !off.isEmpty()) return null;
        int slot = find(p, Weapons::isShield);
        if (slot < 0) return null;
        toOffhand(a, slot);
        return Weapons.isShield(p.getOffhandItem()) ? p.getOffhandItem() : null;
    }

    /** Holds a totem of undying in the off hand, whatever is there now. */
    static boolean totem(Actor a) {
        Player p = a.player();
        if (p.getOffhandItem().is(Items.TOTEM_OF_UNDYING) || p.getMainHandItem().is(Items.TOTEM_OF_UNDYING)) return true;
        int slot = find(p, s -> s.is(Items.TOTEM_OF_UNDYING));
        if (slot < 0) return false;
        toOffhand(a, slot);
        return p.getOffhandItem().is(Items.TOTEM_OF_UNDYING);
    }

    private static int find(Player p, java.util.function.Predicate<ItemStack> m) {
        for (int i = 0; i < 36; i++) if (m.test(p.getInventory().getItem(i))) return i;
        return -1;
    }

    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};

    private static double protection(Player p, ItemStack s, EquipmentSlot slot) {
        if (s.isEmpty() || p.getEquipmentSlotForItem(s) != slot) return -1;
        double[] v = {0};
        s.forEachModifier(slot, (a, m) -> {
            if (m.operation() != AttributeModifier.Operation.ADD_VALUE) return;
            if (a.value() == Attributes.ARMOR.value()) v[0] += m.amount();
            else if (a.value() == Attributes.ARMOR_TOUGHNESS.value()) v[0] += m.amount() * 0.5;
            else if (a.value() == Attributes.MAX_HEALTH.value()) v[0] += m.amount() * 0.5;
        });
        for (var e : s.getOrDefault(DataComponents.ENCHANTMENTS, net.minecraft.world.item.enchantment.ItemEnchantments.EMPTY).entrySet()) {
            if (e.getKey().unwrapKey().map(k -> k.location().getPath().endsWith("protection")).orElse(false)) v[0] += e.getIntValue() * 0.6;
        }
        return v[0];
    }

    /** Puts on the best armour from the inventory and a shield or totem in a free off hand. Returns what changed and what is worn. */
    static JsonObject equipBest(Actor a) {
        Player p = a.player();
        if (p.containerMenu != p.inventoryMenu) a.closeMenu();
        JsonArray put = new JsonArray();
        for (int k = 0; k < 4; k++) {
            EquipmentSlot slot = ARMOR[k];
            double best = protection(p, p.getItemBySlot(slot), slot);
            // Anything worn that gives no protection (elytra, a jetpack, a diving helmet) was put on for its own reason.
            if (!p.getItemBySlot(slot).isEmpty() && best <= 0) continue;
            int from = -1;
            for (int i = 0; i < 36; i++) {
                double v = protection(p, p.getInventory().getItem(i), slot);
                if (v > Math.max(0, best) + 0.01) {
                    best = v;
                    from = i;
                }
            }
            if (from < 0) continue;
            String id = Ser.id(p.getInventory().getItem(from));
            int hotbar = from;
            if (from > 8) {
                // Armour slots swap with the hotbar only: pass through the selected slot and put back what was there.
                hotbar = p.getInventory().selected;
                a.clickSlot(from, hotbar, ClickType.SWAP);
            }
            a.clickSlot(5 + k, hotbar, ClickType.SWAP);
            if (from > 8) a.clickSlot(from, hotbar, ClickType.SWAP);
            if (Ser.id(p.getItemBySlot(slot)).equals(id)) put.add(id);
        }
        if (p.getOffhandItem().isEmpty()) {
            if (shield(a, true) != null || totem(a)) put.add(Ser.id(p.getOffhandItem()));
        }
        JsonObject o = new JsonObject();
        o.add("put_on", put);
        JsonObject worn = new JsonObject();
        for (EquipmentSlot s : ARMOR) if (!p.getItemBySlot(s).isEmpty()) worn.addProperty(s.getName(), Ser.id(p.getItemBySlot(s)));
        if (!p.getOffhandItem().isEmpty()) worn.addProperty("off_hand", Ser.id(p.getOffhandItem()));
        o.add("worn", worn);
        o.addProperty("armor", p.getArmorValue());
        return o;
    }

    /** What is left for a fight, for combat.scan. */
    static JsonObject summary(Actor a) {
        Player p = a.player();
        JsonObject o = new JsonObject();
        int heals = 0, food = 0, totems = p.getOffhandItem().is(Items.TOTEM_OF_UNDYING) ? 1 : 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.isEmpty()) continue;
            if (healRank(p, s) > 0) heals += s.getCount();
            else if (s.getFoodProperties(p) != null && s.getFoodProperties(p).effects().isEmpty()) food += s.getCount();
            if (s.is(Items.TOTEM_OF_UNDYING)) totems++;
        }
        o.addProperty("quick_heals", heals);
        o.addProperty("food_items", food);
        if (totems > 0) o.addProperty("totems", totems);
        o.addProperty("shield", Weapons.isShield(p.getOffhandItem()) || find(p, Weapons::isShield) >= 0);
        return o;
    }

    /** Holds the stack in {@code slot} and starts to eat or drink it. */
    static boolean consume(Actor a, int slot) {
        Inv.toHand(a, slot);
        a.useItem(net.minecraft.world.InteractionHand.MAIN_HAND);
        if (!a.player().isUsingItem()) return false;
        a.holdUse(true);
        return true;
    }
}

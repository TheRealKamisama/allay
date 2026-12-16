package dev.allay.combat;

import com.google.gson.JsonObject;
import dev.allay.api.Ser;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ProjectileWeaponItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.neoforged.neoforge.common.ItemAbilities;
import net.neoforged.neoforge.common.Tags;
import org.jetbrains.annotations.Nullable;

/**
 * Which items in the inventory are weapons and how each is worked. Melee weapons are judged by their attributes, which every
 * mod uses; ranged ones by class, tag and use animation. What the game does not say comes from a {@link CombatData.Profile}.
 */
public final class Weapons {
    private Weapons() {}

    public enum Use {
        /** Left click on full cooldown. */
        MELEE,
        /** Hold right click, let go to shoot (bow, trident). */
        DRAW,
        /** Hold right click to load, click to shoot. */
        CROSSBOW,
        /** One right click per shot (wand, staff, throwable). */
        CLICK,
        /** Keep right click held while aiming (beam, stream). */
        HOLD,
        /** A key binding, for mods that shoot with one (client only). */
        KEY
    }

    /**
     * @param damage   per hit at full charge, an estimate; negative when unknown
     * @param perSecond damage per second, an estimate; negative when unknown
     */
    public record Weapon(int slot, String id, Use use, double damage, double perSecond, int drawTicks, int cooldownTicks, double range,
                         boolean loaded, @Nullable CombatData.Profile profile) {
        public boolean melee() {
            return use == Use.MELEE;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            if (slot >= 0) o.addProperty("slot", slot);
            o.addProperty("use", use.name().toLowerCase());
            if (damage >= 0) o.addProperty("damage", Ser.round(damage));
            if (perSecond >= 0) o.addProperty("dps", Ser.round(perSecond));
            if (!melee()) o.addProperty("range", range);
            if (!loaded) o.addProperty("no_ammo", true);
            if (profile != null) o.addProperty("profile", profile.origin());
            return o;
        }
    }

    /** What shots of an item turned out to do in this game session, learned by watching its projectiles. */
    static final class Learned {
        Ballistics.@Nullable Shot shot;
        int blindShots;
    }

    private static final Map<String, Learned> LEARNED = new ConcurrentHashMap<>();

    static Learned learned(String item) {
        return LEARNED.computeIfAbsent(item, k -> new Learned());
    }

    /** How this weapon's projectile flies: from its profile, from what was seen, else like an arrow. */
    static Ballistics.Shot shot(Weapon w) {
        CombatData.Profile p = w.profile();
        if (p != null && p.speed() >= 0) return new Ballistics.Shot(p.speed(), Math.max(0, p.gravity()), 0.99);
        Learned l = LEARNED.get(w.id());
        if (l != null && l.shot != null) return l.shot;
        // Several shots and never a projectile: it hits at once (a beam or a ray).
        if (l != null && l.blindShots >= 3) return Ballistics.Shot.BEAM;
        if (w.id().equals("minecraft:crossbow")) return new Ballistics.Shot(3.15, 0.05, 0.99);
        if (w.id().equals("minecraft:trident")) return new Ballistics.Shot(2.5, 0.05, 0.99);
        return Ballistics.Shot.ARROW;
    }

    /** Every weapon in the inventory (0-35), best damage per second first; the bare hand is always the last melee one. */
    public static List<Weapon> all(Player p, @Nullable Entity target, @Nullable CombatData.Profile given, @Nullable Predicate<ItemStack> givenFor) {
        List<Weapon> out = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.isEmpty() || (s.isDamageableItem() && s.getMaxDamage() - s.getDamageValue() <= 2)) continue;
            CombatData.Profile profile = given != null && givenFor != null && givenFor.test(s) ? given : CombatData.profileFor(Ser.id(s));
            Weapon ranged = ranged(p, s, i, profile);
            if (ranged != null) out.add(ranged);
            Weapon melee = melee(p, s, i, target);
            if (melee != null && (profile == null || profile.use().equals("melee") || ranged == null || melee.damage() > 4)) out.add(melee);
        }
        double hand = p.getAttributeBaseValue(Attributes.ATTACK_DAMAGE);
        out.add(new Weapon(-1, "hand", Use.MELEE, hand, hand * 2, 0, 0, 3, true, null));
        out.sort(Comparator.comparingDouble(Weapon::perSecond).reversed());
        return out;
    }

    private static @Nullable Weapon melee(Player p, ItemStack s, int slot, @Nullable Entity target) {
        double damage = with(p, s, Attributes.ATTACK_DAMAGE);
        if (damage <= p.getAttributeBaseValue(Attributes.ATTACK_DAMAGE) + 0.01) return null;
        double speed = with(p, s, Attributes.ATTACK_SPEED);
        damage += enchanted(s, target);
        // A mob cannot be hurt again for half a second, so a faster weapon gains nothing.
        return new Weapon(slot, Ser.id(s), Use.MELEE, damage, damage * Math.min(2, Math.max(0.1, speed)), 0, 0, 3, true, CombatData.profileFor(Ser.id(s)));
    }

    /** The player's base value with the modifiers this stack gives in the main hand. */
    static double with(LivingEntity p, ItemStack s, net.minecraft.core.Holder<net.minecraft.world.entity.ai.attributes.Attribute> attribute) {
        double base = p.getAttributeBaseValue(attribute);
        double[] v = {base, 0, 1};
        s.forEachModifier(EquipmentSlot.MAINHAND, (a, m) -> {
            if (a.value() != attribute.value()) return;
            if (m.operation() == AttributeModifier.Operation.ADD_VALUE) v[0] += m.amount();
            else if (m.operation() == AttributeModifier.Operation.ADD_MULTIPLIED_BASE) v[1] += m.amount();
            else v[2] *= 1 + m.amount();
        });
        return (v[0] + v[0] * v[1]) * v[2];
    }

    private static double enchanted(ItemStack s, @Nullable Entity target) {
        double extra = 0;
        ItemEnchantments all = s.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        for (var e : all.entrySet()) {
            int level = e.getIntValue();
            switch (e.getKey().unwrapKey().map(k -> k.location().toString()).orElse("")) {
                case "minecraft:sharpness" -> extra += 0.5 * level + 0.5;
                case "minecraft:smite" -> extra += target != null && target.getType().is(EntityTypeTags.SENSITIVE_TO_SMITE) ? 2.5 * level : 0;
                case "minecraft:bane_of_arthropods" -> extra += target != null && target.getType().is(EntityTypeTags.SENSITIVE_TO_BANE_OF_ARTHROPODS) ? 2.5 * level : 0;
                default -> { }
            }
        }
        return extra;
    }

    private static int level(ItemStack s, String enchantment) {
        for (var e : s.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).entrySet()) {
            if (e.getKey().unwrapKey().map(k -> k.location().toString()).orElse("").equals(enchantment)) return e.getIntValue();
        }
        return 0;
    }

    private static @Nullable Weapon ranged(Player p, ItemStack s, int slot, @Nullable CombatData.Profile profile) {
        String id = Ser.id(s);
        Use use;
        int draw = 20, cooldown = 10;
        double damage = -1, range = 24;
        boolean loaded = true;
        if (profile != null) {
            if (profile.use().equals("melee")) return null;
            use = Use.valueOf(profile.use().toUpperCase());
            if (profile.drawTicks() >= 0) draw = profile.drawTicks();
            if (profile.cooldownTicks() >= 0) cooldown = profile.cooldownTicks();
            if (profile.range() > 0) range = profile.range();
            damage = profile.damage();
        } else if (s.getItem() instanceof TridentItem) {
            // Thrown without Loyalty it is gone: then it is a melee weapon. Riptide throws the player instead.
            if (level(s, "minecraft:loyalty") == 0 || level(s, "minecraft:riptide") > 0) return null;
            use = Use.DRAW;
            draw = 12;
            damage = 8;
            cooldown = 30;
        } else if (s.getItem() instanceof CrossbowItem) {
            use = Use.CROSSBOW;
            draw = CrossbowItem.getChargeDuration(s, p) + 1;
            damage = 9;
        } else if (s.getItem() instanceof BowItem) {
            use = Use.DRAW;
            damage = 6 + level(s, "minecraft:power") * 1.5 + (level(s, "minecraft:power") > 0 ? 1.5 : 0);
        } else if (s.getItem() instanceof ProjectileWeaponItem || s.is(Tags.Items.RANGED_WEAPON_TOOLS)) {
            UseAnim anim = s.getUseAnimation();
            use = anim == UseAnim.CROSSBOW ? Use.CROSSBOW : anim == UseAnim.BOW || anim == UseAnim.SPEAR ? Use.DRAW
                    : s.getUseDuration(p) > 0 ? Use.HOLD : Use.CLICK;
        } else {
            return null;
        }
        if (s.getItem() instanceof ProjectileWeaponItem && (profile == null || !profile.ammoFree())) {
            loaded = !p.getProjectile(s).isEmpty() || CrossbowItem.isCharged(s);
        }
        int cycle = Math.max(1, use == Use.DRAW ? draw + 2 : use == Use.CROSSBOW ? draw + 4 : use == Use.HOLD ? 10 : cooldown);
        return new Weapon(slot, id, use, damage, damage < 0 ? -1 : damage * 20 / cycle, draw, cooldown, range, loaded, profile);
    }

    /** Modded items that do something on a right click in the air and may be weapons: for the agent to look into. */
    static List<String> unknown(Player p, List<Weapon> known) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < 36 && out.size() < 5; i++) {
            ItemStack s = p.getInventory().getItem(i);
            String id = Ser.id(s);
            if (s.isEmpty() || id.startsWith("minecraft:") || out.contains(id) || s.getMaxStackSize() > 1 || s.getFoodProperties(p) != null) continue;
            if (known.stream().anyMatch(w -> w.id().equals(id) && !w.melee())) continue;
            if (isShield(s) || !USABLE.get(s.getItem().getClass())) continue;
            out.add(id);
        }
        return out;
    }

    /** Item classes with their own right click in the air. */
    private static final ClassValue<Boolean> USABLE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("use", net.minecraft.world.level.Level.class, Player.class, net.minecraft.world.InteractionHand.class)
                        .getDeclaringClass() != net.minecraft.world.item.Item.class;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }
    };

    static boolean isShield(ItemStack s) {
        return !s.isEmpty() && s.canPerformAction(ItemAbilities.SHIELD_BLOCK);
    }

    /** Damage left after the target's armour, as the game computes it. */
    static double afterArmor(double damage, double armor, double toughness) {
        double kept = Math.max(armor * 0.2, armor - damage / (2 + toughness / 4));
        return damage * (1 - Math.min(20, Math.max(0, kept)) / 25);
    }

    static double againstArmor(double damage, Entity target) {
        return target instanceof LivingEntity le ? afterArmor(damage, le.getArmorValue(), le.getAttributes().hasAttribute(Attributes.ARMOR_TOUGHNESS)
                ? le.getAttributeValue(Attributes.ARMOR_TOUGHNESS) : 0) : damage;
    }
}

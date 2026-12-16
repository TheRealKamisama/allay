package dev.allay.combat;

import com.google.gson.JsonObject;
import dev.allay.api.Ser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.Tags;
import org.jetbrains.annotations.Nullable;

/** Reads the danger around a player from what both sides know about entities, without naming modded mobs. */
public final class Threats {
    private Threats() {}

    public static String type(Entity e) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
    }

    static boolean owned(Entity e) {
        return e instanceof OwnableEntity o && o.getOwnerUUID() != null;
    }

    /** Who hurt the player last (within about two seconds), or null. */
    static @Nullable Entity lastAttacker(Player p) {
        var src = p.getLastDamageSource();
        return src == null ? null : src.getEntity();
    }

    /** Whether something is after the player: hostile mobs and players who attacked, never pets or neutral mobs that are not angry. */
    public static boolean hostile(Player me, Entity e) {
        // A player nobody named as a target is an opponent only after attacking.
        if (e instanceof Player other) return e != me && other.isAlive() && !other.isSpectator() && Aggressors.is(me, other);
        if (!(e instanceof LivingEntity le) || e == me || !le.isAlive() || owned(e) || me.isAlliedTo(e)) return false;
        if (lastAttacker(me) == e) return true;
        if (e instanceof Mob m && !e.level().isClientSide && m.getTarget() == me) return true;
        if (e instanceof NeutralMob) {
            // Endermen, zombified piglins, wolves: the client knows their anger from synced flags only.
            return e instanceof EnderMan en ? en.isCreepy() : e.level().isClientSide && e instanceof Mob m && m.isAggressive();
        }
        return e instanceof Enemy || e.getType().is(Tags.EntityTypes.BOSSES);
    }

    /** Whether it has noticed the player, as far as that shows. */
    static boolean engaged(Player me, Entity e) {
        if (lastAttacker(me) == e || e instanceof Player) return true;
        if (!(e instanceof Mob m)) return false;
        if (!e.level().isClientSide) return m.getTarget() == me;
        return m.isAggressive() || (e instanceof Creeper c && c.getSwellDir() > 0) || (e instanceof Enemy && e.distanceTo(me) < 5);
    }

    static List<Entity> hostiles(Player me, double radius) {
        List<Entity> out = new ArrayList<>(me.level().getEntities(me, me.getBoundingBox().inflate(radius), e -> e.distanceTo(me) <= radius && hostile(me, e)));
        out.sort(java.util.Comparator.comparingDouble(e -> e.distanceToSqr(me)));
        return out;
    }

    static boolean shoots(Entity e) {
        if (e instanceof Player pl) return pl.getMainHandItem().getItem() instanceof net.minecraft.world.item.ProjectileWeaponItem;
        return e instanceof RangedAttackMob || e instanceof net.minecraft.world.entity.monster.Blaze || e instanceof net.minecraft.world.entity.monster.Ghast
                || e instanceof net.minecraft.world.entity.monster.Shulker;
    }

    /** A creeper about to blow up, at 0 (just started) to 1. */
    static double swelling(Entity e) {
        return e instanceof Creeper c && (c.getSwellDir() > 0 || c.isIgnited()) ? Math.max(0.01, c.getSwelling(1)) : 0;
    }

    /** Distance to stay away from things that are about to hurt an area; 0 when harmless. */
    static double blastRadius(Entity e) {
        if (swelling(e) > 0) return ((Creeper) e).isPowered() ? 12 : 7;
        if (e instanceof PrimedTnt) return 7.5;
        if (e instanceof EvokerFangs) return 2;
        // Lingering potions and dragon breath. Their effects are known to the server only: keep out of any that is not ours.
        if (e instanceof AreaEffectCloud c) return c.getOwner() instanceof Player ? 0 : c.getRadius() + 1.5;
        return 0;
    }

    /** A projectile on its way to the player. */
    record Incoming(Entity projectile, double ticks, Vec3 velocity) {}

    /** The projectile that arrives first within {@code horizon} ticks, or null. */
    static @Nullable Incoming incoming(Player me, int horizon) {
        Incoming first = null;
        Vec3 mid = me.getBoundingBox().getCenter();
        for (Entity e : me.level().getEntities(me, me.getBoundingBox().inflate(24), x -> x instanceof Projectile)) {
            if (((Projectile) e).getOwner() == me) continue;
            Vec3 v = e.getDeltaMovement();
            double v2 = v.lengthSqr();
            if (v2 < 0.04 || e.position().distanceToSqr(e.xOld, e.yOld, e.zOld) < 1e-4 && e.tickCount > 2) continue; // stuck in a block
            Vec3 d = mid.subtract(e.position());
            double t = d.dot(v) / v2;
            if (t < 0 || t > horizon) continue;
            if (d.subtract(v.scale(t)).length() > 1.4) continue;
            if (first == null || t < first.ticks()) first = new Incoming(e, t, v);
        }
        return first;
    }

    /** Whether nothing solid is between two points. */
    static boolean clear(Player p, Vec3 from, Vec3 to) {
        return p.level().clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p)).getType() == HitResult.Type.MISS;
    }

    /** The point of a box nearest to the eye: what a player would aim at when standing close. */
    static Vec3 nearest(AABB b, Vec3 eye) {
        return new Vec3(Math.clamp(eye.x, b.minX, b.maxX), Math.clamp(eye.y, b.minY, b.maxY), Math.clamp(eye.z, b.minZ, b.maxZ));
    }

    static boolean sees(Player p, Entity e) {
        Vec3 eye = p.getEyePosition();
        return clear(p, eye, e.getBoundingBox().getCenter()) || clear(p, eye, e.getEyePosition());
    }

    /** The part of a multi-part mob (a dragon) nearest to the player, else the mob itself. */
    static Entity part(Player p, Entity e) {
        if (!e.isMultipartEntity() || e.getParts() == null) return e;
        Entity best = e;
        double bestD = Double.MAX_VALUE;
        for (Entity part : e.getParts()) {
            double d = part.getBoundingBox().distanceToSqr(p.getEyePosition());
            if (d < bestD) {
                bestD = d;
                best = part;
            }
        }
        return best;
    }

    static double attackDamage(Entity e) {
        if (!(e instanceof LivingEntity le) || !le.getAttributes().hasAttribute(Attributes.ATTACK_DAMAGE)) return 0;
        // A client is not told what others hold adds to their damage: work it out from the item.
        return le.level().isClientSide ? Weapons.with(le, le.getMainHandItem(), Attributes.ATTACK_DAMAGE) : le.getAttributeValue(Attributes.ATTACK_DAMAGE);
    }

    /** How much more health it has than others of its kind: elite mods raise it. 1 when normal or unknown. */
    @SuppressWarnings("unchecked")
    static double healthFactor(LivingEntity e) {
        var type = (net.minecraft.world.entity.EntityType<? extends LivingEntity>) e.getType();
        if (!DefaultAttributes.hasSupplier(type)) return 1;
        double normal = DefaultAttributes.getSupplier(type).getBaseValue(Attributes.MAX_HEALTH);
        return normal <= 0 ? 1 : e.getMaxHealth() / normal;
    }

    static boolean boss(Entity e) {
        return e instanceof Player ? false : e.getType().is(Tags.EntityTypes.BOSSES) || (e instanceof LivingEntity le && e instanceof Enemy && le.getMaxHealth() >= 100);
    }

    static boolean elite(Entity e) {
        return !boss(e) && e instanceof LivingEntity le && !(e instanceof net.minecraft.world.entity.monster.Slime)
                && (healthFactor(le) >= 1.5 || (e.hasCustomName() && e instanceof Enemy));
    }

    private static final Set<Integer> MOVEMENT_NOISE = Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14);

    /**
     * The mob's own synced state (attack phase, charging flag ...) by data index, as both sides see it. Modded bosses show
     * here what they are about to do, so a tactic can react to it ({@code target_data}).
     */
    static Map<String, String> signals(Entity e) {
        Map<String, String> m = new LinkedHashMap<>();
        List<SynchedEntityData.DataValue<?>> values = e.getEntityData().getNonDefaultValues();
        if (values == null) return m;
        for (var v : values) {
            if (MOVEMENT_NOISE.contains(v.id())) continue;
            Object x = v.value();
            if (x instanceof Integer || x instanceof Byte || x instanceof Boolean || x instanceof Enum<?>) m.put(String.valueOf(v.id()), String.valueOf(x).toLowerCase());
            else if (x instanceof String s && s.length() <= 32) m.put(String.valueOf(v.id()), s);
        }
        return m;
    }

    static String pose(Entity e) {
        return e.getPose().name().toLowerCase();
    }

    /** One line about a mob for combat.scan. */
    static JsonObject describe(Player me, Entity e) {
        JsonObject o = new JsonObject();
        o.addProperty("eid", e.getId());
        o.addProperty("type", type(e));
        if (e instanceof Player pl) o.addProperty("name", pl.getGameProfile().getName());
        else if (e.hasCustomName()) o.addProperty("name", e.getName().getString());
        o.addProperty("distance", Ser.round(e.distanceTo(me)));
        o.add("pos", Ser.pos(e.blockPosition()));
        if (e instanceof LivingEntity le) {
            o.addProperty("health", Ser.round(le.getHealth()));
            o.addProperty("max_health", Ser.round(le.getMaxHealth()));
            if (le.getArmorValue() > 0) o.addProperty("armor", le.getArmorValue());
            if (boss(e)) o.addProperty("boss", true);
            if (elite(e)) o.addProperty("elite", true);
            double f = healthFactor(le);
            if (f >= 1.5) o.addProperty("health_vs_normal", Ser.round(f));
            if (le.isBlocking()) o.addProperty("blocking", true);
            if (!le.getMainHandItem().isEmpty()) o.addProperty("holds", Ser.id(le.getMainHandItem()));
        }
        double dmg = attackDamage(e);
        if (dmg > 0) o.addProperty("attack_damage", Ser.round(dmg));
        if (shoots(e)) o.addProperty("ranged", true);
        if (engaged(me, e)) o.addProperty("after_you", true);
        if (!sees(me, e)) o.addProperty("hidden", true);
        if (swelling(e) > 0) o.addProperty("about_to_explode", true);
        return o;
    }
}

package dev.allay.api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.fluids.FluidStack;
import org.jetbrains.annotations.Nullable;

/** Compact JSON for game objects. Keep outputs small: agents pay for every token. */
public final class Ser {
    private Ser() {}

    public static JsonObject pos(BlockPos p) {
        JsonObject o = new JsonObject();
        o.addProperty("x", p.getX());
        o.addProperty("y", p.getY());
        o.addProperty("z", p.getZ());
        return o;
    }

    public static JsonObject vec(Vec3 v) {
        JsonObject o = new JsonObject();
        o.addProperty("x", round(v.x));
        o.addProperty("y", round(v.y));
        o.addProperty("z", round(v.z));
        return o;
    }

    public static double round(double d) {
        return Math.round(d * 100) / 100.0;
    }

    public static String id(ItemStack s) {
        return BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
    }

    public static String id(BlockState s) {
        return BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString();
    }

    /** Item stack. {@code detail} adds data components (enchantments, stored energy, contents ...). */
    public static @Nullable JsonObject item(ItemStack s, boolean detail, @Nullable HolderLookup.Provider regs) {
        if (s.isEmpty()) return null;
        JsonObject o = new JsonObject();
        o.addProperty("id", id(s));
        o.addProperty("count", s.getCount());
        o.addProperty("name", s.getHoverName().getString());
        if (s.isDamageableItem()) {
            o.addProperty("damage", s.getDamageValue());
            o.addProperty("max_damage", s.getMaxDamage());
        }
        // What a bucket, tank or cell holds.
        try {
            net.neoforged.neoforge.fluids.FluidUtil.getFluidContained(s).ifPresent(f -> {
                JsonObject fl = fluid(f);
                if (fl != null) o.add("fluid", fl);
            });
        } catch (RuntimeException ignored) {
            // a broken fluid capability must not break the listing
        }
        DataComponentPatch patch = s.getComponentsPatch();
        if (!patch.isEmpty()) {
            if (!detail && regs != null) {
                // Short plain values tell otherwise identical stacks apart (an Engineer's Blueprint's category).
                JsonObject variant = variant(patch, regs);
                if (variant != null) o.add("variant", variant);
            }
            if (detail && regs != null) {
                JsonElement c = DataComponentPatch.CODEC
                        .encodeStart(regs.createSerializationContext(JsonOps.INSTANCE), patch)
                        .result()
                        .orElse(null);
                if (c != null) o.add("components", c);
            } else {
                o.addProperty("has_components", true);
            }
        }
        return o;
    }

    /** Components that are not already shown (damage) or are noise for telling stacks apart. */
    private static final java.util.Set<String> NOT_VARIANT = java.util.Set.of("minecraft:damage", "minecraft:repair_cost",
            "minecraft:max_damage", "minecraft:max_stack_size", "minecraft:unbreakable", "minecraft:rarity");

    /** Added components whose value encodes to a short string, number or boolean, by component id; null if none. */
    static @Nullable JsonObject variant(DataComponentPatch patch, HolderLookup.Provider regs) {
        JsonObject v = null;
        var ops = regs.createSerializationContext(JsonOps.INSTANCE);
        for (var e : patch.entrySet()) {
            if (e.getValue().isEmpty()) continue;
            var key = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(e.getKey());
            if (key == null || NOT_VARIANT.contains(key.toString()) || e.getKey().codec() == null) continue;
            try {
                JsonElement enc = net.minecraft.core.component.TypedDataComponent.createUnchecked(e.getKey(), e.getValue().get())
                        .encodeValue(ops).result().orElse(null);
                if (enc != null && enc.isJsonPrimitive() && enc.getAsJsonPrimitive().toString().length() <= 48) {
                    if (v == null) v = new JsonObject();
                    v.add(key.toString(), enc);
                }
            } catch (RuntimeException ignored) {
                // skip components that cannot encode on their own
            }
            if (v != null && v.size() >= 4) break;
        }
        return v;
    }

    public static JsonObject block(BlockState state, boolean withProperties) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id(state));
        if (withProperties && !state.getProperties().isEmpty()) o.add("state", props(state));
        return o;
    }

    public static JsonObject props(BlockState state) {
        JsonObject p = new JsonObject();
        for (Property<?> prop : state.getProperties()) p.addProperty(prop.getName(), valueName(state, prop));
        return p;
    }

    private static <T extends Comparable<T>> String valueName(BlockState state, Property<T> prop) {
        return prop.getName(state.getValue(prop));
    }

    public static @Nullable JsonObject fluid(FluidStack f) {
        if (f.isEmpty()) return null;
        JsonObject o = new JsonObject();
        o.addProperty("id", BuiltInRegistries.FLUID.getKey(f.getFluid()).toString());
        o.addProperty("amount_mb", f.getAmount());
        o.addProperty("name", f.getHoverName().getString());
        return o;
    }

    /** Entity summary, with distance from {@code origin} when given. */
    public static JsonObject entity(Entity e, @Nullable Vec3 origin) {
        JsonObject o = new JsonObject();
        o.addProperty("eid", e.getId());
        o.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString());
        o.addProperty("name", e.getName().getString());
        o.add("pos", vec(e.position()));
        if (origin != null) o.addProperty("distance", round(e.position().distanceTo(origin)));
        if (e instanceof LivingEntity le) {
            o.addProperty("health", round(le.getHealth()));
            o.addProperty("max_health", round(le.getMaxHealth()));
        }
        if (e instanceof Enemy) o.addProperty("hostile", true);
        if (e instanceof Player) o.addProperty("player", true);
        if (e instanceof ItemEntity ie) o.add("item", item(ie.getItem(), false, null));
        if (e.isVehicle()) o.addProperty("has_passengers", true);
        return o;
    }

    /** NBT → JSON (lossy for numeric types but readable). Large tags are truncated to {@code maxChars}. */
    public static JsonElement nbt(Tag tag, int maxChars) {
        JsonElement j = NbtOps.INSTANCE.convertTo(JsonOps.INSTANCE, tag);
        String s = j.toString();
        if (s.length() <= maxChars) return j;
        JsonObject o = new JsonObject();
        o.addProperty("truncated", true);
        o.addProperty("size_chars", s.length());
        if (tag instanceof CompoundTag ct) o.add("keys", dev.allay.bridge.Json.strings(ct.getAllKeys()));
        o.addProperty("preview", s.substring(0, maxChars));
        return o;
    }

    public static String lower(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }
}

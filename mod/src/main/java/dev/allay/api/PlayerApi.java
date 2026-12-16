package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** The actor's own state and inventory. */
public final class PlayerApi {
    private PlayerApi() {}

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("player.state")
                .desc("The actor's position, rotation, health, food, XP, armor, effects, held items, game mode and the "
                        + "block it is looking at. may_fly and flying appear when flight is allowed (action_fly_to).")
                .actor()
                .handler(PlayerApi::state));

        r.register(RpcMethod.<Ctx>builder("player.inventory")
                .desc("The actor's inventory. Slots: 0-8 hotbar, 9-35 main, 36-39 armor (feet..head), 40 offhand. "
                        + "Also returns totals per item id. detail=true adds item components (enchantments, stored energy ...).")
                .params(Schema.object()
                        .opt("detail", Schema.bool(false), "Include item data components")
                        .opt("filter", Schema.array(Schema.str()), "Only items matching these specs (id, #tag or substring)"))
                .actor()
                .handler(PlayerApi::inventory));
    }

    static JsonObject state(Ctx c) {
        Actor a = c.actor();
        Player p = a.player();
        JsonObject o = new JsonObject();
        o.addProperty("name", p.getName().getString());
        o.addProperty("uuid", p.getUUID().toString());
        o.addProperty("dimension", p.level().dimension().location().toString());
        o.add("pos", Ser.vec(p.position()));
        o.add("block_pos", Ser.pos(p.blockPosition()));
        o.addProperty("yaw", Ser.round(p.getYRot()));
        o.addProperty("pitch", Ser.round(p.getXRot()));
        o.addProperty("facing", p.getDirection().getName());
        o.addProperty("health", Ser.round(p.getHealth()));
        o.addProperty("max_health", Ser.round(p.getMaxHealth()));
        o.addProperty("food", p.getFoodData().getFoodLevel());
        o.addProperty("saturation", Ser.round(p.getFoodData().getSaturationLevel()));
        o.addProperty("xp_level", p.experienceLevel);
        o.addProperty("air", p.getAirSupply());
        o.addProperty("armor", p.getArmorValue());
        o.addProperty("game_mode", p.isSpectator() ? "spectator" : p.isCreative() ? "creative" : "survival");
        o.addProperty("on_ground", p.onGround());
        if (p.mayFly()) {
            o.addProperty("may_fly", true);
            o.addProperty("flying", p.getAbilities().flying);
        }
        // The game shows the world only as its chunks arrive: with a lagging server a player can stand in (or fall
        // through) an empty world that is not there yet. Say so instead of reporting a fall into nothing as normal.
        if (!p.level().isLoaded(p.blockPosition()) || p.getY() < p.level().getMinBuildHeight()) {
            o.addProperty("terrain_loaded", false);
            o.addProperty("warning", "the terrain around the player is not loaded here yet (server lagging or just joined): "
                    + "wait before acting; if the player falls into nothing, teleport back with a command if allowed");
        }
        if (p.isInWater()) o.addProperty("in_water", true);
        if (p.isInLava()) o.addProperty("in_lava", true);
        if (p.isSleeping()) o.addProperty("sleeping", true);
        if (p.isCrouching()) o.addProperty("crouching", true);
        if (p.isPassenger() && p.getVehicle() != null) o.addProperty("riding", BuiltInRegistries.ENTITY_TYPE.getKey(p.getVehicle().getType()).toString());
        o.addProperty("selected_slot", p.getInventory().selected);
        o.add("main_hand", Ser.item(p.getMainHandItem(), false, p.level().registryAccess()));
        o.add("off_hand", Ser.item(p.getOffhandItem(), false, p.level().registryAccess()));
        o.addProperty("reach", Ser.round(p.blockInteractionRange()));
        o.addProperty("movement_speed", Ser.round(p.getAttributeValue(Attributes.MOVEMENT_SPEED)));
        JsonArray effects = new JsonArray();
        for (MobEffectInstance e : p.getActiveEffects()) {
            effects.add(Json.obj(
                    "id", e.getEffect().unwrapKey().map(k -> k.location().toString()).orElse("?"),
                    "amplifier", e.getAmplifier(),
                    "seconds", e.isInfiniteDuration() ? -1 : e.getDuration() / 20));
        }
        if (!effects.isEmpty()) o.add("effects", effects);

        HitResult hit = lookTarget(p);
        if (hit instanceof BlockHitResult bh && hit.getType() == HitResult.Type.BLOCK) {
            JsonObject t = Ser.block(p.level().getBlockState(bh.getBlockPos()), false);
            t.add("pos", Ser.pos(bh.getBlockPos()));
            t.addProperty("face", bh.getDirection().getName());
            o.add("looking_at", t);
        }
        // A water or lava surface in front of the block (filling a bowl or bucket aims at it, and looking_at ignores it).
        Vec3 eye = p.getEyePosition();
        Vec3 end = eye.add(p.getViewVector(1f).scale(p.blockInteractionRange()));
        HitResult fh = p.level().clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.SOURCE_ONLY, p));
        if (fh instanceof BlockHitResult fb && fh.getType() == HitResult.Type.BLOCK) {
            var fluid = p.level().getFluidState(fb.getBlockPos());
            if (!fluid.isEmpty()) o.add("looking_at_fluid", Json.obj("id", BuiltInRegistries.FLUID.getKey(fluid.getType()).toString(),
                    "pos", Ser.pos(fb.getBlockPos()), "source", fluid.isSource()));
        }
        return o;
    }

    /** Block the player is looking at within reach (works on both sides, unlike Minecraft.hitResult). */
    public static HitResult lookTarget(Player p) {
        Vec3 eye = p.getEyePosition();
        Vec3 end = eye.add(p.getViewVector(1f).scale(p.blockInteractionRange()));
        return p.level().clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
    }

    static JsonObject inventory(Ctx c) {
        Player p = c.actor().player();
        boolean detail = c.p().bool("detail", false);
        List<String> filter = c.p().strings("filter");
        Predicate<ItemStack> match = Lookup.items(filter);
        Inventory inv = p.getInventory();
        JsonArray items = new JsonArray();
        JsonObject totals = new JsonObject();
        java.util.Map<String, Integer> sums = new java.util.LinkedHashMap<>();
        int free = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) {
                if (i < 36) free++;
                continue;
            }
            if (!match.test(s)) continue;
            JsonObject o = Ser.item(s, detail, p.level().registryAccess());
            o.addProperty("slot", i);
            items.add(o);
            sums.merge(Ser.id(s), s.getCount(), Integer::sum);
        }
        sums.forEach(totals::addProperty);
        JsonObject o = new JsonObject();
        o.add("items", items);
        o.add("totals", totals);
        o.addProperty("free_slots", free);
        o.addProperty("selected_slot", inv.selected);
        if (!p.containerMenu.equals(p.inventoryMenu)) o.addProperty("open_menu", true);
        return o;
    }
}

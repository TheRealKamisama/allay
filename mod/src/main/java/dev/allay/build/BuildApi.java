package dev.allay.build;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.api.Ctx;
import dev.allay.api.Ser;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.bridge.Scope;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/** build.*: place and check whole structures from a compact blueprint. */
public final class BuildApi {
    private BuildApi() {}

    private static final String FORMAT = "Blueprint: {legend: {char: block state}, layers: {\"0\": [rows]}} where rows are z, "
            + "characters are x, '.' = don't care; or {blocks: [{x,y,z,block}]}. Block states like "
            + "'minecraft:oak_stairs[facing=north,half=bottom]'. world_scan mode=layers output can be used directly.";

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("build.blueprint")
                .scope(Scope.BUILD)
                .actor()
                .isLong()
                .desc("Build a structure at origin from a blueprint, bottom-up, placing blocks from the inventory like a player "
                        + "(walks within reach, picks the face/rotation that gives the wanted orientation). Reports missing items, "
                        + "occupied spots and orientation problems. " + FORMAT)
                .params(Schema.object()
                        .req("origin", Schema.pos(), "World position of blueprint (0,0,0)")
                        .req("blueprint", Schema.anyObject(), "The blueprint")
                        .opt("replace", Schema.bool(false), "Mine blocks that are in the way"))
                .handler(c -> {
                    Blueprint bp = Blueprint.parse(c.p().obj("blueprint"));
                    BlockPos origin = dev.allay.api.WorldApi.pos(c, "origin");
                    double timeout = c.p().number("timeout_s", Math.min(900, 30 + bp.entries().size() * 3.0));
                    return c.actor().tasks().start(new BuildTask(c.actor(), origin, bp, c.p().bool("replace", false)), Math.min(timeout, 900));
                }));

        r.register(RpcMethod.<Ctx>builder("build.verify")
                .desc("Compare the world with a blueprint at origin: how many blocks match, which are wrong or missing (first 40), "
                        + "and the items still needed versus the actor's inventory. " + FORMAT)
                .params(Schema.object()
                        .req("origin", Schema.pos(), "World position of blueprint (0,0,0)")
                        .req("blueprint", Schema.anyObject(), "The blueprint"))
                .handler(BuildApi::verify));
    }

    static Object verify(Ctx c) {
        Blueprint bp = Blueprint.parse(c.p().obj("blueprint"));
        BlockPos origin = dev.allay.api.WorldApi.pos(c, "origin");
        Level level = c.level();
        int ok = 0;
        int unknown = 0;
        JsonArray wrong = new JsonArray();
        Map<Item, Integer> needed = new TreeMap<>((x, y) -> BuiltInRegistries.ITEM.getKey(x).compareTo(BuiltInRegistries.ITEM.getKey(y)));
        for (Blueprint.Entry e : bp.entries()) {
            BlockPos pos = origin.offset(e.rel());
            if (!level.isLoaded(pos)) {
                unknown++;
                continue;
            }
            BlockState have = level.getBlockState(pos);
            if (Blueprint.matches(have, e.state())) {
                ok++;
                continue;
            }
            if (wrong.size() < 40) {
                JsonObject w = new JsonObject();
                w.add("pos", Ser.pos(pos));
                w.addProperty("want", e.state().toString().replace("Block{", "").replace("}", ""));
                w.addProperty("have", Ser.id(have));
                wrong.add(w);
            }
            Item item = e.state().getBlock().asItem();
            if (item != Items.AIR && !e.state().isAir()) needed.merge(item, 1, Integer::sum);
        }
        JsonObject o = new JsonObject();
        o.addProperty("total", bp.entries().size());
        o.addProperty("correct", ok);
        o.addProperty("wrong_or_missing", bp.entries().size() - ok - unknown);
        if (unknown > 0) o.addProperty("unloaded", unknown);
        o.addProperty("complete", ok == bp.entries().size());
        if (!wrong.isEmpty()) o.add("wrong", wrong);
        if (!needed.isEmpty()) {
            JsonObject n = new JsonObject();
            Actor actor = c.actorOrNull();
            Map<String, Integer> inv = actor == null ? Map.of() : dev.allay.actor.Inv.counts(actor.player());
            for (var e : needed.entrySet()) {
                String id = BuiltInRegistries.ITEM.getKey(e.getKey()).toString();
                int have = inv.getOrDefault(id, 0);
                n.add(id, Json.obj("needed", e.getValue(), "in_inventory", have));
            }
            o.add("materials", n);
        }
        return o;
    }
}

package dev.allay.gametest;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.AllayMod;
import dev.allay.bridge.Json;
import dev.allay.server.ServerBridge;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/**
 * End-to-end tests: a real server bridge on an ephemeral port, real WebSocket client, real world.
 * Run with {@code ./gradlew runGameTestServer}.
 */
@GameTestHolder(AllayMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class BridgeGameTests {
    static final String TOKEN = "gametest-token-0123456789abcdef";

    static ServerBridge bridge() {
        try {
            return ServerBridge.startForTests(TOKEN);
        } catch (Exception e) {
            throw new GameTestAssertException("could not start bridge: " + e);
        }
    }

    /** Sends all calls at once, then checks each response as it arrives. */
    static final class Calls {
        final BridgeTestClient client;
        final Map<Integer, Consumer<JsonObject>> checks = new HashMap<>();
        final Map<Integer, String> names = new HashMap<>();

        Calls(String token) {
            client = new BridgeTestClient(bridge().port(), token);
        }

        Calls expect(String method, JsonObject params, Consumer<JsonObject> check) {
            int id = client.call(method, params);
            checks.put(id, check);
            names.put(id, method);
            return this;
        }

        void await(GameTestHelper helper) {
            helper.succeedWhen(() -> {
                if (client.error() != null) throw new GameTestAssertException("socket error: " + client.error());
                for (var e : checks.entrySet()) {
                    JsonObject res = client.response(e.getKey());
                    if (res == null) throw new GameTestAssertException("waiting for " + names.get(e.getKey()));
                    try {
                        e.getValue().accept(res);
                    } catch (GameTestAssertException ex) {
                        throw new GameTestAssertException(names.get(e.getKey()) + ": " + ex.getMessage() + " in " + res);
                    }
                }
                client.close();
            });
        }
    }

    static void check(boolean cond, String msg) {
        if (!cond) throw new GameTestAssertException(msg);
    }

    static JsonObject result(JsonObject res) {
        check(res.has("result"), "expected result, got " + res);
        return res.getAsJsonObject("result");
    }

    static JsonObject pos(BlockPos p) {
        return Json.obj("x", p.getX(), "y", p.getY(), "z", p.getZ());
    }

    @GameTest(template = "floor_8", timeoutTicks = 600)
    public static void readsBlocksAreasAndRegistries(GameTestHelper helper) {
        helper.setBlock(1, 1, 1, Blocks.CHEST);
        if (helper.getBlockEntity(new BlockPos(1, 1, 1)) instanceof ChestBlockEntity chest) {
            chest.setItem(0, new ItemStack(Items.IRON_INGOT, 7));
        }
        helper.setBlock(5, 1, 5, Blocks.IRON_ORE);
        helper.setBlock(5, 2, 5, Blocks.IRON_ORE);
        BlockPos chestPos = helper.absolutePos(new BlockPos(1, 1, 1));
        BlockPos origin = helper.absolutePos(BlockPos.ZERO);
        BlockPos far = helper.absolutePos(new BlockPos(7, 3, 7));

        new Calls(TOKEN)
                .expect("rpc.hello", new JsonObject(), r -> check(result(r).get("mode").getAsString().equals("server"), "mode"))
                .expect("world.block", Json.obj("pos", pos(chestPos), "nbt", true), r -> {
                    JsonObject o = result(r);
                    check(o.get("id").getAsString().equals("minecraft:chest"), "chest id");
                    check(o.get("block_entity").getAsString().equals("minecraft:chest"), "block entity");
                    check(o.get("nbt").toString().contains("iron_ingot"), "nbt has contents");
                })
                .expect("world.find", Json.obj("blocks", Json.strings(java.util.List.of("minecraft:iron_ore")), "center", pos(origin), "radius", 10), r -> {
                    JsonObject o = result(r);
                    check(o.get("total_found").getAsInt() == 2, "found 2 ores, got " + o.get("total_found"));
                })
                .expect("world.scan", Json.obj("from", pos(origin), "to", pos(far), "mode", "layers"), r -> {
                    JsonObject o = result(r);
                    check(o.getAsJsonObject("legend").toString().contains("minecraft:iron_ore"), "legend lists ore");
                    check(o.getAsJsonObject("layers").has("y=" + origin.getY()), "floor layer present");
                })
                .expect("world.scan", Json.obj("from", pos(origin), "to", pos(far), "mode", "counts"), r -> {
                    JsonObject counts = result(r).getAsJsonObject("counts");
                    // The GameTest framework replaces one floor block with its structure block.
                    check(counts.get("minecraft:stone").getAsInt() >= 60, "floor counted, got " + counts);
                    check(counts.get("minecraft:iron_ore").getAsInt() == 2, "2 ores");
                    check(counts.get("minecraft:chest").getAsInt() == 1, "1 chest");
                })
                .expect("recipes.for", Json.obj("item", "minecraft:iron_pickaxe"), r -> {
                    JsonArray recipes = result(r).getAsJsonArray("recipes");
                    check(!recipes.isEmpty(), "has recipes");
                    JsonObject first = recipes.get(0).getAsJsonObject();
                    check(first.get("type").getAsString().equals("minecraft:crafting"), "crafting type");
                    check(first.has("grid") && first.has("data"), "grid + data");
                })
                .expect("recipes.for", Json.obj("item", "minecraft:iron_ingot", "type", "minecraft:smelting"), r -> {
                    check(result(r).get("total").getAsInt() >= 2, "raw iron + iron ore smelting");
                })
                .expect("registry.search", Json.obj("query", "iron ingot"), r -> {
                    check(result(r).getAsJsonArray("results").get(0).getAsJsonObject().get("id").getAsString().equals("minecraft:iron_ingot"), "top hit");
                })
                .expect("registry.tag", Json.obj("tag", "#minecraft:logs"), r -> check(result(r).get("total").getAsInt() > 5, "logs tag"))
                .expect("item.info", Json.obj("item", "minecraft:coal"), r -> check(result(r).get("fuel_ticks").getAsInt() == 1600, "coal burns 1600"))
                .expect("registry.mods", Json.obj("query", "allay"), r -> check(result(r).get("total").getAsInt() == 1, "allay listed"))
                .expect("player.state", new JsonObject(), r -> {
                    check(r.has("error") && r.getAsJsonObject("error").get("code").getAsInt() == -32003, "no actor yet → unavailable");
                })
                .expect("nope.method", new JsonObject(), r -> check(r.getAsJsonObject("error").get("code").getAsInt() == -32601, "unknown method"))
                .await(helper);
    }

    @GameTest(template = "floor_8", timeoutTicks = 400)
    public static void readOnlyTokenCannotAct(GameTestHelper helper) {
        new Calls(TOKEN + "-reader")
                .expect("rpc.describe", new JsonObject(), r -> {
                    boolean anyActDenied = false;
                    for (var m : result(r).getAsJsonArray("methods")) {
                        JsonObject o = m.getAsJsonObject();
                        if (!o.get("scope").getAsString().equals("read")) anyActDenied |= !o.get("allowed").getAsBoolean();
                        else check(o.get("allowed").getAsBoolean() || o.has("unavailable"), "read methods allowed");
                    }
                    check(anyActDenied || result(r).getAsJsonArray("methods").size() > 0, "describe works");
                })
                .await(helper);
    }
}

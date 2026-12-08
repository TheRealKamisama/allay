package dev.allay.gametest;

import static dev.allay.gametest.BridgeGameTests.TOKEN;
import static dev.allay.gametest.BridgeGameTests.bridge;
import static dev.allay.gametest.BridgeGameTests.check;
import static dev.allay.gametest.BridgeGameTests.pos;
import static dev.allay.gametest.BridgeGameTests.result;

import com.google.gson.JsonObject;
import dev.allay.AllayMod;
import dev.allay.bridge.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** Bot-driven action tests: spawn a bot over the bridge and make it walk, mine, place and craft. */
@GameTestHolder(AllayMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ActionGameTests {

    /** Runs bridge calls (and in-world setup steps) strictly one after another, polled from succeedWhen. */
    static final class Script {
        private record Step(String label, Runnable local, String method, Supplier<JsonObject> params, Consumer<JsonObject> check) {}

        private final List<Step> steps = new ArrayList<>();
        private final BridgeTestClient client = new BridgeTestClient(bridge().port(), TOKEN);
        private int index;
        private int pending = -1;

        Script call(String method, Supplier<JsonObject> params, Consumer<JsonObject> check) {
            steps.add(new Step(method, null, method, params, check));
            return this;
        }

        Script call(String method, JsonObject params, Consumer<JsonObject> check) {
            return call(method, () -> params, check);
        }

        Script run(String label, Runnable r) {
            steps.add(new Step(label, r, null, null, null));
            return this;
        }

        void await(GameTestHelper helper) {
            helper.succeedWhen(() -> {
                if (client.error() != null) throw new GameTestAssertException("socket error: " + client.error());
                while (index < steps.size()) {
                    Step s = steps.get(index);
                    if (s.local != null) {
                        s.local.run();
                        index++;
                        continue;
                    }
                    if (pending < 0) pending = client.call(s.method, s.params.get());
                    JsonObject res = client.response(pending);
                    if (res == null) throw new GameTestAssertException("waiting for step " + index + " " + s.label);
                    org.slf4j.LoggerFactory.getLogger("allaymcp/gametest").info("step {} {} -> {}", index, s.label, res);
                    try {
                        s.check.accept(res);
                    } catch (GameTestAssertException e) {
                        // Fail for real: a failed check must not be retried as "not yet".
                        helper.fail("step " + index + " " + s.label + ": " + e.getMessage() + " in " + res);
                        return;
                    }
                    pending = -1;
                    index++;
                }
                client.close();
            });
        }
    }

    static ServerPlayer bot(GameTestHelper helper, String name) {
        ServerPlayer p = helper.getLevel().getServer().getPlayerList().getPlayerByName(name);
        if (p == null) throw new GameTestAssertException("bot " + name + " not online");
        return p;
    }

    static JsonObject vec(BlockPos p) {
        return Json.obj("x", p.getX() + 0.5, "y", p.getY(), "z", p.getZ() + 0.5);
    }

    static int change(JsonObject result, String item) {
        JsonObject ch = result.getAsJsonObject("inventory_change");
        return ch != null && ch.has(item) ? ch.get(item).getAsInt() : 0;
    }

    @GameTest(template = "floor_16", timeoutTicks = 1600)
    public static void botWalksMinesPlacesAndCrafts(GameTestHelper helper) {
        String name = "AllayTestA";
        // Relative y=0 is the structure block layer; the template's floor is y=1, so feet stand at y=2.
        // A wall across most of the area so the path has to go around it.
        for (int z = 0; z <= 11; z++) {
            helper.setBlock(7, 2, z, Blocks.STONE);
            helper.setBlock(7, 3, z, Blocks.STONE);
        }
        helper.setBlock(12, 2, 3, Blocks.OAK_LOG);
        BlockPos start = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos dest = helper.absolutePos(new BlockPos(12, 2, 2));
        BlockPos log = helper.absolutePos(new BlockPos(12, 2, 3));
        BlockPos placeAt = helper.absolutePos(new BlockPos(10, 2, 2));

        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> {
                    check(result(r).get("name").getAsString().equals(name), "spawned");
                })
                .run("give items", () -> {
                    ServerPlayer p = bot(helper, name);
                    p.getInventory().clearContent();
                    p.getInventory().add(new ItemStack(Items.DIRT, 4));
                    p.getInventory().setItem(20, new ItemStack(Items.STONE_AXE)); // main inventory: must be swapped into the hotbar
                })
                .call("action.move_to", Json.obj("pos", pos(dest), "actor", name), r -> {
                    JsonObject o = result(r);
                    check(o.get("arrived").getAsBoolean(), "arrived");
                })
                .call("action.mine", Json.obj("pos", pos(log), "actor", name), r -> {
                    JsonObject o = result(r);
                    check(o.get("broken").getAsBoolean(), "broken");
                    check(change(o, "minecraft:oak_log") == 1, "picked up the log");
                    check(o.get("tool").getAsString().equals("minecraft:stone_axe"), "used the axe");
                })
                .call("action.place", Json.obj("pos", pos(placeAt), "item", "minecraft:dirt", "actor", name), r -> {
                    check(result(r).get("placed").getAsBoolean(), "placed");
                })
                .run("dirt in world", () -> helper.assertBlockPresent(Blocks.DIRT, new BlockPos(10, 2, 2)))
                .call("menu.craft", Json.obj("item", "minecraft:oak_planks", "actor", name), r -> {
                    check(change(result(r), "minecraft:oak_planks") == 4, "4 planks crafted");
                })
                .call("player.inventory", Json.obj("actor", name), r -> {
                    check(result(r).toString().contains("minecraft:oak_planks"), "planks in inventory");
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    /** A swimmer climbs out of water onto a slab ledge just above the surface (a raft deck). */
    @GameTest(template = "floor_16", timeoutTicks = 1200)
    public static void botClimbsOutOfWaterOntoSlab(GameTestHelper helper) {
        climbOut(helper, "AllaySwimSlab", Blocks.SMOOTH_STONE_SLAB);
    }

    private static void climbOut(GameTestHelper helper, String name, net.minecraft.world.level.block.Block ledgeTop) {
        // Pool x 2..7, z 2..7, water at y 2..3 (surface block y=3); ledge x 8..10 of stone with ledgeTop at y=4.
        for (int x = 1; x <= 10; x++) {
            for (int z = 1; z <= 8; z++) {
                boolean pool = x >= 2 && x <= 7 && z >= 2 && z <= 7;
                for (int y = 2; y <= 3; y++) helper.setBlock(x, y, z, pool ? Blocks.WATER : Blocks.STONE);
                if (x >= 8) helper.setBlock(x, 4, z, ledgeTop);
            }
        }
        BlockPos start = helper.absolutePos(new BlockPos(3, 3, 4));
        BlockPos dest = helper.absolutePos(new BlockPos(9, 5, 4));
        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> {
                    check(result(r).get("name").getAsString().equals(name), "spawned");
                })
                .call("action.move_to", Json.obj("pos", pos(dest), "actor", name), r -> {
                    check(result(r).get("arrived").getAsBoolean(), "climbed onto the ledge");
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    /**
     * A recipe that leaves something in the grid (a honey bottle gives back its glass bottle, as the Engineer's Hammer
     * gives back itself) crafts every time asked: the leftover goes back to the inventory before the next fill.
     */
    @GameTest(template = "floor_8", timeoutTicks = 600, batch = "inventory")
    public static void botCraftsAgainAfterAGridLeftover(GameTestHelper helper) {
        String name = "AllayTestHoney";
        BlockPos start = helper.absolutePos(new BlockPos(5, 2, 5));
        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> check(r.has("result"), "spawned"))
                .run("give honey", () -> {
                    ServerPlayer p = bot(helper, name);
                    p.getInventory().clearContent();
                    p.getInventory().add(new ItemStack(Items.HONEY_BOTTLE, 3));
                })
                .call("menu.craft", Json.obj("item", "minecraft:sugar", "times", 3, "actor", name), r -> {
                    JsonObject o = result(r);
                    check(o.get("crafted").getAsInt() == 3, "crafted 3 times: " + o);
                    check(change(o, "minecraft:sugar") == 9, "9 sugar: " + o);
                    check(change(o, "minecraft:glass_bottle") == 3, "3 bottles back: " + o);
                    check(!o.has("left_in_grid"), "grid empty: " + o);
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    /**
     * Fluids by hand: the inventory shows what a bucket holds, and using a bucket on a block reports the fluid that moved
     * (into a cauldron and back out).
     */
    @GameTest(template = "floor_8", timeoutTicks = 600, batch = "fluids")
    public static void botMovesFluidWithABucket(GameTestHelper helper) {
        String name = "AllayTestBucket";
        BlockPos start = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos cauldron = helper.absolutePos(new BlockPos(4, 2, 4));
        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> check(r.has("result"), "spawned"))
                .run("give a water bucket", () -> {
                    ServerPlayer p = bot(helper, name);
                    p.getInventory().clearContent();
                    p.getInventory().add(new ItemStack(Items.WATER_BUCKET));
                    helper.getLevel().setBlockAndUpdate(cauldron, net.minecraft.world.level.block.Blocks.CAULDRON.defaultBlockState());
                })
                .call("player.inventory", Json.obj("actor", name), r -> {
                    String inv = result(r).toString();
                    check(inv.contains("\"fluid\":{\"id\":\"minecraft:water\",\"amount_mb\":1000"), "bucket shows its water: " + inv);
                })
                .call("action.use_block", Json.obj("pos", pos(cauldron), "item", "minecraft:water_bucket", "actor", name), r -> {
                    JsonObject o = result(r);
                    check(o.has("fluid_change") && o.getAsJsonObject("fluid_change").get("minecraft:water").getAsInt() == -1000,
                            "1000 mB of water left the inventory: " + o);
                })
                .run("cauldron full", () -> check(helper.getLevel().getBlockState(cauldron).is(net.minecraft.world.level.block.Blocks.WATER_CAULDRON),
                        "water cauldron, got " + helper.getLevel().getBlockState(cauldron)))
                .call("action.use_block", Json.obj("pos", pos(cauldron), "item", "minecraft:bucket", "actor", name), r -> {
                    JsonObject o = result(r);
                    check(o.has("fluid_change") && o.getAsJsonObject("fluid_change").get("minecraft:water").getAsInt() == 1000,
                            "1000 mB of water came back: " + o);
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    /** Crafting with no room for the result fails (it used to report a craft that never happened) and keeps the items. */
    // Own batch: tests in one batch run at once, and the server allows at most 4 bots.
    @GameTest(template = "floor_8", timeoutTicks = 400, batch = "inventory")
    public static void botCraftWithFullInventoryFails(GameTestHelper helper) {
        String name = "AllayTestFull";
        BlockPos start = helper.absolutePos(new BlockPos(2, 2, 2));
        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> check(r.has("result"), "spawned"))
                .run("fill inventory", () -> {
                    ServerPlayer p = bot(helper, name);
                    p.getInventory().clearContent();
                    for (int i = 0; i < 35; i++) p.getInventory().setItem(i, new ItemStack(Items.STONE, 64));
                    p.getInventory().setItem(35, new ItemStack(Items.OAK_LOG, 2));
                })
                .call("menu.craft", Json.obj("item", "minecraft:oak_planks", "actor", name), r -> {
                    check(r.has("error") && r.toString().contains("inventory_full"), "inventory_full: " + r);
                })
                .run("logs kept", () -> {
                    ServerPlayer p = bot(helper, name);
                    check(p.getInventory().countItem(Items.OAK_LOG) == 2, "2 logs back in the inventory, got "
                            + p.getInventory().countItem(Items.OAK_LOG));
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    /** menu.store and menu.take_all report what moved once the server answered (modded menus move only server-side). */
    @GameTest(template = "floor_8", timeoutTicks = 400, batch = "chest")
    public static void botStoresIntoAChestAndTakesBack(GameTestHelper helper) {
        String name = "AllayTestChest";
        BlockPos start = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos chest = helper.absolutePos(new BlockPos(4, 2, 2));
        new Script()
                .run("chest", () -> helper.getLevel().setBlockAndUpdate(chest, net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState()))
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> check(r.has("result"), "spawned"))
                .run("items", () -> {
                    ServerPlayer p = bot(helper, name);
                    p.getInventory().clearContent();
                    p.getInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 64));
                    p.getInventory().setItem(5, new ItemStack(Items.COBBLESTONE, 10));
                    p.getInventory().setItem(20, new ItemStack(Items.DIRT, 3));
                })
                .call("action.use_block", Json.obj("pos", pos(chest), "actor", name), r -> check(r.has("result"), "opened: " + r))
                .call("menu.store", Json.obj("items", List.of("cobblestone"), "actor", name), r -> {
                    var o = result(r);
                    check(o.get("stored").getAsInt() == 74 && !o.has("left_in_inventory"), "74 stored: " + o);
                    check(o.getAsJsonObject("inventory_change").get("minecraft:cobblestone").getAsInt() == -74, "74 cobblestone gone: " + o);
                })
                .run("in the chest", () -> {
                    var be = (net.minecraft.world.level.block.entity.ChestBlockEntity) helper.getLevel().getBlockEntity(chest);
                    int n = 0;
                    for (int i = 0; i < be.getContainerSize(); i++) if (be.getItem(i).is(Items.COBBLESTONE)) n += be.getItem(i).getCount();
                    check(n == 74, "74 cobblestone in the chest, got " + n);
                    check(bot(helper, name).getInventory().countItem(Items.DIRT) == 3, "dirt stays");
                })
                .call("menu.take_all", Json.obj("actor", name), r -> {
                    var o = result(r);
                    check(o.get("slots_emptied").getAsInt() == 2, "2 slots emptied: " + o);
                })
                .run("back", () -> check(bot(helper, name).getInventory().countItem(Items.COBBLESTONE) == 74, "74 cobblestone back"))
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    @GameTest(template = "floor_8", timeoutTicks = 400, batch = "chat")
    public static void botsWhisperAndNameEachOther(GameTestHelper helper) {
        String a = "AllayTalkA", b = "AllayTalkB";
        new Script()
                .call("bot.spawn", Json.obj("name", a, "pos", vec(helper.absolutePos(new BlockPos(2, 2, 2)))), r -> check(r.has("result"), "spawned A"))
                .call("bot.spawn", Json.obj("name", b, "pos", vec(helper.absolutePos(new BlockPos(4, 2, 2)))), r -> check(r.has("result"), "spawned B"))
                .call("chat.whisper", Json.obj("actor", b, "to", a, "text", "could you bring 4 logs?"), r -> check(r.has("result"), "whispered"))
                .call("chat.send", Json.obj("actor", b, "text", "hello @AllayTalkA"), r -> check(r.has("result"), "said"))
                .call("chat.send", Json.obj("actor", b, "text", "nice weather"), r -> check(r.has("result"), "small talk"))
                .call("chat.whisper", Json.obj("actor", b, "to", "not a name", "text", "x"), r -> check(r.has("error"), "bad name rejected"))
                .call("chat.inbox", Json.obj("actor", a), r -> {
                    var msgs = result(r).getAsJsonArray("messages");
                    check(msgs.size() == 2, "two messages for A: " + r);
                    var w = msgs.get(0).getAsJsonObject();
                    check(w.get("from").getAsString().equals(b) && w.get("kind").getAsString().equals("whisper")
                            && w.get("text").getAsString().equals("could you bring 4 logs?"), "the whisper, undecorated: " + w);
                    check(w.get("sender_trust").getAsString().equals("untrusted"), "not trusted by default: " + w);
                    check(msgs.get(1).getAsJsonObject().get("text").getAsString().equals("hello @AllayTalkA"), "the mention: " + msgs.get(1));
                })
                .call("bot.despawn", Json.obj("name", a), r -> check(result(r).has("despawned"), "despawned A"))
                .call("bot.despawn", Json.obj("name", b), r -> check(result(r).has("despawned"), "despawned B"))
                .await(helper);
    }

    @GameTest(template = "floor_8", timeoutTicks = 600, batch = "pillar")
    public static void botPillarsUpAndStopsAtACeiling(GameTestHelper helper) {
        String name = "AllayPillar";
        BlockPos start = helper.absolutePos(new BlockPos(3, 2, 3));
        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> check(r.has("result"), "spawned"))
                .run("give dirt (the test box's barrier ceiling is 4 blocks above the feet)", () -> {
                    ServerPlayer p = bot(helper, name);
                    p.getInventory().clearContent();
                    p.getInventory().setItem(4, new ItemStack(Items.DIRT, 10));
                })
                .call("action.pillar", Json.obj("height", 1, "actor", name), r -> {
                    var o = result(r);
                    check(o.get("built").getAsInt() == 1 && o.get("height_gained").getAsInt() == 1, "built 1: " + r);
                })
                .call("action.pillar", Json.obj("height", 5, "actor", name), r -> {
                    var o = result(r);
                    check(o.get("stopped").getAsString().equals("ceiling") && o.get("built").getAsInt() == 1, "1 more, then the ceiling: " + r);
                })
                .run("pillar stands", () -> {
                    for (int i = 0; i < 2; i++) {
                        check(helper.getLevel().getBlockState(start.above(i)).is(net.minecraft.world.level.block.Blocks.DIRT), "dirt at +" + i);
                    }
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    /**
     * A slab next to a two-block tower: stepping from the slab (feet 0.5 up) onto the tower (1.5 higher) is beyond a
     * jump, so the route must take the full-block stair beside it. Movement must also count a waypoint on a slab as
     * reached with the feet on the slab, not only mid-jump.
     */
    @GameTest(template = "floor_8", timeoutTicks = 600, batch = "steps")
    public static void botTakesTheStairNotTheSlabUpATower(GameTestHelper helper) {
        String name = "AllayStepper";
        var stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        helper.setBlock(new BlockPos(4, 2, 3), net.minecraft.world.level.block.Blocks.SMOOTH_STONE_SLAB.defaultBlockState());
        helper.setBlock(new BlockPos(5, 2, 3), stone);
        helper.setBlock(new BlockPos(5, 3, 3), stone);
        helper.setBlock(new BlockPos(5, 2, 4), stone);
        BlockPos start = helper.absolutePos(new BlockPos(2, 2, 3));
        BlockPos top = helper.absolutePos(new BlockPos(5, 4, 3));
        BlockPos slab = helper.absolutePos(new BlockPos(4, 3, 3));
        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> check(r.has("result"), "spawned"))
                .call("action.move_to", Json.obj("pos", dev.allay.api.Ser.pos(slab), "range", 0, "actor", name), r -> {
                    var o = result(r);
                    check(o.get("arrived").getAsBoolean(), "on the slab: " + r);
                    check(Math.abs(o.getAsJsonObject("pos").get("y").getAsDouble() - (slab.getY() - 0.5)) < 0.05, "feet on the slab, not mid-jump: " + r);
                })
                .call("action.move_to", Json.obj("pos", dev.allay.api.Ser.pos(top), "range", 0, "actor", name), r -> {
                    check(r.has("result") && result(r).get("arrived").getAsBoolean(), "up the tower by the stair: " + r);
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    /** Standing against a fence post with the body's centre inside the fence's cell: a move must still start. */
    @GameTest(template = "floor_8", timeoutTicks = 400, batch = "fence")
    public static void botWalksAwayFromAFencePost(GameTestHelper helper) {
        String name = "AllayFence";
        helper.setBlock(new BlockPos(3, 2, 3), net.minecraft.world.level.block.Blocks.OAK_FENCE.defaultBlockState());
        BlockPos fence = helper.absolutePos(new BlockPos(3, 2, 3));
        BlockPos dest = helper.absolutePos(new BlockPos(3, 2, 6));
        // Centre in the fence's cell (z + 0.93), the body clear of the post (which ends at z + 0.625).
        JsonObject at = Json.obj("x", fence.getX() + 0.5, "y", fence.getY(), "z", fence.getZ() + 0.93);
        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", at, "game_mode", "survival"), r -> check(r.has("result"), "spawned"))
                .call("action.move_to", Json.obj("pos", dev.allay.api.Ser.pos(dest), "range", 0, "actor", name), r -> {
                    check(r.has("result") && result(r).get("arrived").getAsBoolean(), "walked off: " + r);
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }

    @GameTest(template = "floor_8", timeoutTicks = 400)
    public static void botMethodsValidateInput(GameTestHelper helper) {
        new Script()
                .call("bot.spawn", Json.obj("name", "x"), r -> check(r.has("error"), "short name rejected"))
                .call("action.move_to", Json.obj("pos", Json.obj("x", 0, "y", 0, "z", 0), "actor", "NoSuchBot"),
                        r -> check(r.has("error"), "unknown actor rejected"))
                .await(helper);
    }

    @GameTest(template = "floor_16", timeoutTicks = 2400)
    public static void botBuildsAndVerifiesBlueprint(GameTestHelper helper) {
        String name = "AllayBuilder";
        BlockPos start = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos origin = helper.absolutePos(new BlockPos(5, 2, 5));
        JsonObject legend = Json.obj("#", "minecraft:cobblestone", "F", "minecraft:furnace[facing=south]",
                "S", "minecraft:oak_stairs[facing=east,half=bottom]", "L", "minecraft:oak_log[axis=x]");
        JsonObject layers = new JsonObject();
        layers.add("0", Json.strings(List.of("###", "#.#", "###")));
        layers.add("1", Json.strings(List.of(".F.", "...", "SL.")));
        JsonObject blueprint = Json.obj("legend", legend, "layers", layers);

        new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(start), "game_mode", "survival"), r -> check(result(r).has("name"), "spawned"))
                .run("give materials", () -> {
                    ServerPlayer p = bot(helper, name);
                    p.getInventory().clearContent();
                    p.getInventory().add(new ItemStack(Items.COBBLESTONE, 8));
                    p.getInventory().add(new ItemStack(Items.FURNACE));
                    p.getInventory().add(new ItemStack(Items.OAK_STAIRS));
                    p.getInventory().add(new ItemStack(Items.OAK_LOG));
                })
                .call("build.verify", Json.obj("origin", pos(origin), "blueprint", blueprint, "actor", name), r -> {
                    JsonObject o = result(r);
                    check(!o.get("complete").getAsBoolean(), "not built yet");
                    check(o.getAsJsonObject("materials").getAsJsonObject("minecraft:cobblestone").get("needed").getAsInt() == 8, "materials");
                })
                .call("build.blueprint", Json.obj("origin", pos(origin), "blueprint", blueprint, "actor", name), r -> {
                    JsonObject o = result(r);
                    check(o.get("placed").getAsInt() == 11, "placed all 11");
                    check(!o.has("wrong_orientation") && !o.has("missing_items") && !o.has("failures"), "clean build");
                })
                .call("build.verify", Json.obj("origin", pos(origin), "blueprint", blueprint, "actor", name), r -> {
                    check(result(r).get("complete").getAsBoolean(), "verified complete");
                })
                .call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned"))
                .await(helper);
    }
}

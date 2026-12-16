package dev.allay.gametest;

import static dev.allay.gametest.ActionGameTests.bot;
import static dev.allay.gametest.ActionGameTests.change;
import static dev.allay.gametest.ActionGameTests.vec;
import static dev.allay.gametest.BridgeGameTests.check;
import static dev.allay.gametest.BridgeGameTests.pos;
import static dev.allay.gametest.BridgeGameTests.result;

import com.google.gson.JsonObject;
import dev.allay.AllayMod;
import dev.allay.actor.PathFinder;
import dev.allay.bridge.Json;
import dev.allay.gametest.ActionGameTests.Script;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** The failures of the 2026-12-15 play-test: shafts, buried blocks, full inventories, refused clicks, water and flight. */
@GameTestHolder(AllayMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class TerrainGameTests {
    private static void fill(GameTestHelper h, int x0, int y0, int z0, int x1, int y1, int z1, Block b) {
        for (BlockPos p : BlockPos.betweenClosed(x0, y0, z0, x1, y1, z1)) h.setBlock(p, b);
    }

    /** Error data of a failed call, checked to have the reason. */
    private static JsonObject failure(JsonObject r, String reason) {
        check(r.has("error"), "expected " + reason + ", got " + r);
        JsonObject d = r.getAsJsonObject("error").getAsJsonObject("data");
        check(d != null && d.has("reason") && d.get("reason").getAsString().equals(reason), "expected " + reason + ", got " + r);
        return d;
    }

    private static Script spawn(GameTestHelper h, String name, BlockPos rel, String mode, ItemStack... items) {
        return new Script()
                .call("bot.spawn", Json.obj("name", name, "pos", vec(h.absolutePos(rel)), "game_mode", mode), r -> check(r.has("result"), "spawned: " + r))
                .run("items", () -> {
                    ServerPlayer p = bot(h, name);
                    p.getInventory().clearContent();
                    p.getInventory().selected = 0;
                    for (int i = 0; i < items.length; i++) p.getInventory().setItem(i, items[i].copy());
                });
    }

    private static void finish(Script s, GameTestHelper h, String name) {
        s.call("bot.despawn", Json.obj("name", name), r -> check(result(r).has("despawned"), "despawned")).await(h);
    }

    private static ItemStack of(Item i, int n) {
        return new ItemStack(i, n);
    }

    private static JsonObject at(BlockPos p, String name, Object... more) {
        JsonObject o = Json.obj(more);
        o.add("pos", pos(p));
        o.addProperty("actor", name);
        return o;
    }

    /** The floor of a shaft with air under it: says what breaking it means, and does it when asked to. */
    @GameTest(template = "tall_9", timeoutTicks = 600, batch = "shaft1")
    public static void floorOfAShaftWouldFall(GameTestHelper h) {
        fill(h, 3, 2, 3, 5, 8, 5, Blocks.DIRT);
        fill(h, 4, 4, 4, 4, 8, 4, Blocks.AIR);
        h.setBlock(4, 6, 4, Blocks.DIRT);
        BlockPos floor = h.absolutePos(new BlockPos(4, 6, 4));
        Script s = spawn(h, "AllayShaft", new BlockPos(4, 7, 4), "survival")
                .call("action.mine", at(floor, "AllayShaft"), r -> check(failure(r, "would_fall").get("fall").getAsInt() == 3, "falls 3: " + r))
                .run("not broken", () -> h.assertBlockPresent(Blocks.DIRT, new BlockPos(4, 6, 4)))
                .call("action.mine", at(floor, "AllayShaft", "approach", false), r -> check(result(r).get("broken").getAsBoolean(), "broken: " + r));
        finish(s, h, "AllayShaft");
    }

    /** On a bridge there is a side to step to: the block under the feet is still broken from there, without falling. */
    @GameTest(template = "tall_9", timeoutTicks = 600, batch = "shaft1")
    public static void bridgeBlockIsBrokenFromTheSide(GameTestHelper h) {
        fill(h, 1, 6, 4, 7, 6, 4, Blocks.DIRT);
        Script s = spawn(h, "AllayBridge", new BlockPos(4, 7, 4), "survival")
                .call("action.mine", at(h.absolutePos(new BlockPos(4, 6, 4)), "AllayBridge", "collect", false),
                        r -> check(result(r).get("broken").getAsBoolean(), "broken: " + r))
                .run("beside the hole, not over it", () -> {
                    ServerPlayer p = bot(h, "AllayBridge");
                    check(p.onGround() && p.getY() == h.absolutePos(new BlockPos(4, 7, 4)).getY()
                            && Math.floor(p.getX()) != h.absolutePos(new BlockPos(4, 7, 4)).getX(), "fell or walked back: at " + p.position());
                });
        finish(s, h, "AllayBridge");
    }

    @GameTest(template = "tall_9", timeoutTicks = 1600, batch = "shaft2")
    public static void digsDownAndStopsBeforeLavaAndCaves(GameTestHelper h) {
        String name = "AllayDigger";
        fill(h, 1, 2, 1, 7, 9, 7, Blocks.DIRT);
        fill(h, 4, 2, 4, 4, 6, 4, Blocks.STONE);
        h.setBlock(5, 4, 4, Blocks.LAVA);
        Script s = spawn(h, name, new BlockPos(4, 10, 4), "survival", of(Items.DIAMOND_SHOVEL, 1), of(Items.DIAMOND_PICKAXE, 1))
                .call("action.dig_down", Json.obj("actor", name, "depth", 2), r -> {
                    JsonObject o = result(r);
                    check(o.get("dug").getAsInt() == 2 && o.get("stopped").getAsString().equals("done") && o.get("depth_gained").getAsInt() == 2, "dug 2: " + r);
                    check(change(o, "minecraft:dirt") == 2, "2 dirt: " + r);
                })
                .call("action.dig_down", Json.obj("actor", name, "depth", 10), r -> {
                    JsonObject o = result(r);
                    check(o.get("stopped").getAsString().equals("fluid") && o.get("fluid").getAsString().contains("lava"), "stopped at the lava: " + r);
                    check(o.get("dug").getAsInt() == 3, "dirt and 2 stone first: " + r);
                    check(change(o, "minecraft:cobblestone") == 2, "with the pickaxe: " + r);
                })
                .run("a cave instead of the lava", () -> {
                    fill(h, 3, 2, 3, 5, 5, 5, Blocks.AIR);
                    fill(h, 4, 5, 4, 4, 7, 4, Blocks.DIRT);
                    ServerPlayer p = bot(h, name);
                    BlockPos up = h.absolutePos(new BlockPos(4, 8, 4));
                    p.teleportTo(up.getX() + 0.5, up.getY(), up.getZ() + 0.5);
                })
                .run("open the cave up by one", () -> h.setBlock(4, 1, 4, Blocks.AIR))
                .call("action.dig_down", Json.obj("actor", name, "depth", 10), r -> {
                    JsonObject o = result(r);
                    check(o.get("stopped").getAsString().equals("would_fall") && o.get("fall").getAsInt() > 3, "stopped above the cave: " + r);
                    check(o.get("dug").getAsInt() == 2, "2 blocks first: " + r);
                });
        finish(s, h, name);
    }

    /** Nothing to stand on near a buried target: fails at once, names the surface, and mine_many leaves it for later. */
    @GameTest(template = "tall_9", timeoutTicks = 1200, batch = "shaft2")
    public static void buriedBlocksAreReportedNotSearchedFor(GameTestHelper h) {
        String name = "AllayBuried";
        fill(h, 0, 2, 0, 8, 9, 8, Blocks.DIRT);
        fill(h, 3, 2, 3, 5, 2, 5, Blocks.GRAVEL);
        fill(h, 6, 9, 4, 7, 9, 4, Blocks.GRAVEL);
        BlockPos buried = h.absolutePos(new BlockPos(4, 2, 4));
        Script s = spawn(h, name, new BlockPos(2, 10, 4), "survival")
                .call("action.move_to", at(buried, name, "range", 3), r -> {
                    JsonObject d = failure(r, "buried");
                    check(d.get("nodes_searched").getAsInt() == 0, "no search: " + r);
                    check(d.getAsJsonObject("surface").get("y").getAsInt() == h.absolutePos(new BlockPos(0, 10, 0)).getY(), "the surface: " + r);
                })
                .call("action.mine_many", Json.obj("actor", name, "blocks", Json.strings(List.of("minecraft:gravel")), "count", 8, "radius", 9), r -> {
                    JsonObject o = result(r);
                    check(o.get("mined").getAsInt() == 2, "the 2 on the surface: " + r);
                    JsonObject u = o.getAsJsonObject("unreachable");
                    check(u != null && u.get("blocks").getAsInt() == 9 && u.has("nearest"), "the 9 buried ones: " + r);
                })
                .call("action.mine", at(buried, name, "approach", false), r -> {
                    failure(r, "out_of_reach");
                    check(!r.toString().contains("approach=true"), "no advice to search: " + r);
                });
        finish(s, h, name);
    }

    /** A sealed chamber is recognised from its own side, whatever the size of the world around it. */
    @GameTest(template = "tall_9", timeoutTicks = 100, batch = "shaft2")
    public static void sealedGoalIsClosedOff(GameTestHelper h) {
        fill(h, 4, 2, 4, 8, 5, 8, Blocks.STONE);
        fill(h, 5, 2, 5, 7, 3, 7, Blocks.AIR);
        BlockPos start = h.absolutePos(new BlockPos(1, 2, 1)), goal = h.absolutePos(new BlockPos(6, 2, 6));
        check(PathFinder.closedOff(h.getLevel(), start, List.of(goal)), "sealed");
        fill(h, 4, 2, 6, 4, 3, 6, Blocks.AIR);
        check(!PathFinder.closedOff(h.getLevel(), start, List.of(goal)), "a door opens it");
        check(PathFinder.find(h.getLevel(), start, goal::equals, goal, 5_000).complete(), "and the search agrees");
        h.succeed();
    }

    /** The geometry of the report: the drop is in the next cell, but outside the box the game picks items up from. */
    @GameTest(template = "floor_8", timeoutTicks = 400, batch = "drops")
    public static void collectsADropAtTheFarEdgeOfTheNextBlock(GameTestHelper h) {
        String name = "AllayCollect";
        BlockPos cell = h.absolutePos(new BlockPos(3, 2, 4));
        Script s = new Script()
                .call("bot.spawn", Json.obj("name", name, "game_mode", "survival",
                        "pos", Json.obj("x", cell.getX() + 0.53, "y", cell.getY(), "z", cell.getZ() + 0.68)), r -> check(r.has("result"), "spawned"))
                .run("drops", () -> {
                    bot(h, name).getInventory().clearContent();
                    drop(h, cell.getX() + 0.13, cell.getY(), cell.getZ() - 0.87, of(Items.COBBLESTONE, 2));
                    // On top of a wall three blocks high: nobody walks there.
                    fill(h, 6, 2, 6, 6, 4, 6, Blocks.STONE);
                    BlockPos top = h.absolutePos(new BlockPos(6, 5, 6));
                    drop(h, top.getX() + 0.5, top.getY(), top.getZ() + 0.5, of(Items.DIAMOND, 1));
                })
                .call("action.collect_items", Json.obj("actor", name, "radius", 6), r -> {
                    JsonObject o = result(r);
                    check(o.getAsJsonObject("collected").get("minecraft:cobblestone").getAsInt() == 2, "picked up: " + r);
                    JsonObject left = o.getAsJsonArray("items_left").get(0).getAsJsonObject();
                    check(left.get("item").getAsString().equals("minecraft:diamond") && left.get("why").getAsString().equals("out_of_reach"), "diamond left: " + r);
                    check(!o.get("note").getAsString().contains("out of time"), "not a timeout: " + r);
                });
        finish(s, h, name);
    }

    private static void drop(GameTestHelper h, double x, double y, double z, ItemStack st) {
        ItemEntity e = new ItemEntity(h.getLevel(), x, y, z, st, 0, 0, 0);
        h.getLevel().addFreshEntity(e);
    }

    /** item='empty' with every slot taken: the chest still opens; only a tool that would take the click is refused. */
    @GameTest(template = "floor_8", timeoutTicks = 600, batch = "drops")
    public static void opensAChestWithAFullInventory(GameTestHelper h) {
        String name = "AllayFullHand";
        h.setBlock(4, 2, 4, Blocks.CHEST);
        BlockPos chest = h.absolutePos(new BlockPos(4, 2, 4));
        JsonObject open = at(chest, name, "item", "empty");
        Script s = spawn(h, name, new BlockPos(2, 2, 4), "survival")
                .run("36 full stacks", () -> {
                    for (int i = 0; i < 36; i++) bot(h, name).getInventory().setItem(i, of(Items.COBBLESTONE, 64));
                })
                .call("action.use_block", at(chest.above(), name), r -> failure(r, "no_block"))
                .call("action.use_block", open, r -> {
                    JsonObject o = result(r);
                    check(o.has("menu") && o.has("hand_note") && o.get("held").getAsString().equals("minecraft:cobblestone"), "opened: " + r);
                })
                .call("menu.close", Json.obj("actor", name), r -> check(r.has("result"), "closed"))
                .run("room on another stack", () -> {
                    bot(h, name).getInventory().setItem(0, of(Items.COBBLESTONE, 10));
                    bot(h, name).getInventory().setItem(20, of(Items.COBBLESTONE, 50));
                })
                .call("action.use_block", open, r -> {
                    JsonObject o = result(r);
                    check(o.has("menu") && o.get("held").getAsString().equals("empty") && !o.has("hand_note"), "merged, bare hand: " + r);
                })
                .run("nothing lost", () -> check(bot(h, name).getInventory().countItem(Items.COBBLESTONE) == 34 * 64 + 60, "all cobblestone kept"))
                .call("menu.close", Json.obj("actor", name), r -> check(r.has("result"), "closed"))
                .run("only tools", () -> {
                    for (int i = 0; i < 36; i++) bot(h, name).getInventory().setItem(i, of(Items.IRON_PICKAXE, 1));
                })
                .call("action.use_block", open, r -> check(failure(r, "inventory_full").get("held").getAsString().equals("minecraft:iron_pickaxe"), "names it: " + r));
        finish(s, h, name);
    }

    /** Furnaces in a row, a neighbour that swallows the click, and a block that refuses its spot. */
    @GameTest(template = "floor_8", timeoutTicks = 800, batch = "place")
    public static void placesAgainstBlocksThatReact(GameTestHelper h) {
        String name = "AllayFurnace";
        BlockPos a = h.absolutePos(new BlockPos(3, 2, 5)), b = a.east(), swallowed = h.absolutePos(new BlockPos(5, 2, 2));
        h.setBlock(6, 2, 2, Blocks.STONE);
        // What a mod's handler did on that server: the floor block answers "success" and nothing is placed.
        java.util.function.Consumer<PlayerInteractEvent.RightClickBlock> handler = e -> {
            if (!e.getPos().equals(swallowed.below()) || e.getLevel() != h.getLevel()) return;
            e.setCanceled(true);
            e.setCancellationResult(InteractionResult.SUCCESS_NO_ITEM_USED);
        };
        NeoForge.EVENT_BUS.addListener(PlayerInteractEvent.RightClickBlock.class, handler);
        Script s = spawn(h, name, new BlockPos(3, 2, 2), "survival", of(Items.FURNACE, 8), of(Items.SUGAR_CANE, 1))
                .call("action.place", at(a, name, "item", "minecraft:furnace"), r -> check(result(r).get("placed").getAsBoolean(), "first: " + r))
                .call("action.place", at(b, name, "item", "minecraft:furnace", "against", "west"), r -> check(result(r).get("placed").getAsBoolean(), "against it: " + r))
                .call("action.place", at(swallowed, name, "item", "minecraft:furnace"), r -> check(result(r).get("placed").getAsBoolean(), "by another neighbour: " + r))
                .run("clear", () -> h.setBlock(5, 2, 2, Blocks.AIR))
                .call("action.place", at(swallowed, name, "item", "minecraft:furnace", "against", "down"), r -> {
                    JsonObject d = failure(r, "not_placed");
                    check(d.get("result").getAsString().equals("success_no_item_used") && d.get("clicked").getAsString().equals("minecraft:stone")
                            && d.get("tries").getAsInt() == 2, "says what it clicked: " + r);
                })
                .run("handler off", () -> NeoForge.EVENT_BUS.unregister(handler))
                .call("action.place", at(h.absolutePos(new BlockPos(1, 2, 6)), name, "item", "minecraft:sugar_cane"), r -> {
                    JsonObject d = failure(r, "not_placed");
                    check(d.get("result").getAsString().equals("fail") && d.get("item").getAsString().equals("minecraft:sugar_cane"), "refused spot: " + r);
                });
        finish(s, h, name);
    }

    /** Standing half inside the target on a low block (a cable, here a slab): steps clear of it, then places. */
    @GameTest(template = "floor_8", timeoutTicks = 600, batch = "place")
    public static void stepsClearOfTheTargetFromALowBlock(GameTestHelper h) {
        String name = "AllayAside";
        h.setBlock(3, 2, 4, Blocks.SMOOTH_STONE_SLAB);
        BlockPos target = h.absolutePos(new BlockPos(4, 2, 4));
        Script s = new Script()
                .call("bot.spawn", Json.obj("name", name, "game_mode", "survival",
                        "pos", Json.obj("x", target.getX() - 0.11, "y", target.getY() + 0.5, "z", target.getZ() + 0.5)), r -> check(r.has("result"), "spawned"))
                .run("stone", () -> {
                    bot(h, name).getInventory().clearContent();
                    bot(h, name).getInventory().setItem(0, of(Items.STONE, 1));
                })
                .call("action.place", at(target, name, "item", "minecraft:stone"), r -> check(result(r).get("placed").getAsBoolean(), "placed: " + r));
        finish(s, h, name);
    }

    @GameTest(template = "floor_8", timeoutTicks = 600, batch = "place")
    public static void transferToASlotSaysWhatHappened(GameTestHelper h) {
        String name = "AllayTransfer";
        h.setBlock(4, 2, 4, Blocks.FURNACE);
        // Furnace menu: 0 input, 1 fuel, 2 result, 3-29 inventory, 30-38 hotbar.
        Script s = spawn(h, name, new BlockPos(2, 2, 4), "survival", of(Items.COBBLESTONE, 20), of(Items.COAL, 10), of(Items.CHARCOAL, 5), of(Items.COAL, 64))
                .call("action.use_block", at(h.absolutePos(new BlockPos(4, 2, 4)), name), r -> check(result(r).has("menu"), "opened: " + r))
                .call("menu.transfer", Json.obj("actor", name, "from", 30, "to", 1), r -> failure(r, "slot_refused"))
                .call("menu.transfer", Json.obj("actor", name, "from", 31, "to", 1, "count", 3), r -> check(result(r).get("moved").getAsInt() == 3, "3 coal: " + r))
                .call("menu.transfer", Json.obj("actor", name, "from", 32, "to", 1, "count", 2), r -> failure(r, "slot_occupied"))
                .call("menu.transfer", Json.obj("actor", name, "from", 33, "to", 1), r -> {
                    check(result(r).get("moved").getAsInt() == 61, "up to a full stack: " + r);
                })
                .call("menu.transfer", Json.obj("actor", name, "from", 33, "to", 1), r -> failure(r, "slot_full"))
                .run("nothing lost", () -> {
                    var inv = bot(h, name).getInventory();
                    check(inv.countItem(Items.COAL) == 10 && inv.countItem(Items.COBBLESTONE) == 20 && inv.countItem(Items.CHARCOAL) == 5, "the rest is back");
                });
        finish(s, h, name);
    }

    /** Pillaring up with a current running through the cell: works where it is shallow, and says what to do where it is deep. */
    @GameTest(template = "floor_16", timeoutTicks = 1200, batch = "water")
    public static void pillarsOutOfFlowingWater(GameTestHelper h) {
        String name = "AllayCurrent";
        // A channel along x with the source at one end.
        fill(h, 1, 2, 3, 12, 3, 5, Blocks.STONE);
        fill(h, 2, 2, 4, 12, 3, 4, Blocks.AIR);
        h.setBlock(2, 2, 4, Blocks.WATER);
        Script s = new Script().call("bot.spawn", Json.obj("name", name, "pos", vec(h.absolutePos(new BlockPos(14, 2, 4))), "game_mode", "survival"),
                        r -> check(r.has("result"), "spawned"))
                .run("blocks", () -> {
                    bot(h, name).getInventory().clearContent();
                    bot(h, name).getInventory().setItem(0, of(Items.COBBLESTONE, 8));
                })
                .run("water has spread", () -> {
                    if (h.getBlockState(new BlockPos(8, 2, 4)).getFluidState().isEmpty()) {
                        throw new net.minecraft.gametest.framework.GameTestAssertException("not yet");
                    }
                    BlockPos p = h.absolutePos(new BlockPos(4, 2, 4));
                    bot(h, name).teleportTo(p.getX() + 0.9, p.getY(), p.getZ() + 0.5);
                })
                .call("action.pillar", Json.obj("actor", name, "height", 2, "item", "minecraft:cobblestone"),
                        r -> check(failure(r, "not_placed").get("in_water").getAsBoolean(), "too deep: " + r))
                .run("further down, where it is shallow", () -> {
                    BlockPos p = h.absolutePos(new BlockPos(8, 2, 4));
                    bot(h, name).teleportTo(p.getX() + 0.9, p.getY(), p.getZ() + 0.5);
                })
                .call("action.pillar", Json.obj("actor", name, "height", 2, "item", "minecraft:cobblestone"), r -> check(result(r).get("built").getAsInt() == 2, "built 2: " + r));
        finish(s, h, name);
    }

    /** A bucket works along the line of sight: scoops a source, pours against a face, and not through a wall. */
    @GameTest(template = "floor_16", timeoutTicks = 800, batch = "water")
    public static void bucketScoopsAndPours(GameTestHelper h) {
        String name = "AllayScoop";
        fill(h, 4, 2, 4, 6, 2, 6, Blocks.STONE);
        h.setBlock(5, 2, 5, Blocks.LAVA);
        fill(h, 10, 2, 5, 10, 4, 5, Blocks.STONE);
        BlockPos lava = h.absolutePos(new BlockPos(5, 2, 5)), wall = h.absolutePos(new BlockPos(10, 2, 5));
        Script s = spawn(h, name, new BlockPos(8, 2, 5), "survival", of(Items.BUCKET, 1))
                .call("action.use_block", at(lava, name, "item", "minecraft:bucket"), r -> {
                    JsonObject o = result(r);
                    check(o.has("fluid_change") && o.getAsJsonObject("fluid_change").get("minecraft:lava").getAsInt() == 1000, "scooped: " + r);
                })
                .run("source gone", () -> h.assertBlockPresent(Blocks.AIR, new BlockPos(5, 2, 5)))
                .call("action.use_block", at(wall, name, "item", "minecraft:lava_bucket", "face", "east", "approach", false), r -> failure(r, "not_in_sight"))
                .call("action.use_block", at(wall, name, "item", "minecraft:lava_bucket", "face", "west"), r -> {
                    JsonObject o = result(r);
                    check(o.has("fluid_change") && o.getAsJsonObject("fluid_change").get("minecraft:lava").getAsInt() == -1000, "poured: " + r);
                })
                .run("lava against the wall", () -> {
                    h.assertBlockPresent(Blocks.LAVA, new BlockPos(9, 2, 5));
                    h.setBlock(9, 2, 5, Blocks.AIR);
                });
        finish(s, h, name);
    }

    @GameTest(template = "floor_16", timeoutTicks = 1200, batch = "flight")
    public static void fliesOverAWallHoversAndLands(GameTestHelper h) {
        String name = "AllayFlyer";
        fill(h, 7, 2, 0, 7, 4, 15, Blocks.STONE);
        BlockPos hover = h.absolutePos(new BlockPos(12, 4, 8)), ground = h.absolutePos(new BlockPos(2, 2, 2));
        Script s = spawn(h, name, new BlockPos(3, 2, 8), "creative")
                .call("player.state", Json.obj("actor", name), r -> check(result(r).get("may_fly").getAsBoolean() && !result(r).get("flying").getAsBoolean(), "may fly: " + r))
                .call("action.fly_to", at(hover, name, "range", 0), r -> {
                    JsonObject o = result(r);
                    check(o.get("flying").getAsBoolean(), "hovers: " + r);
                    JsonObject p = o.getAsJsonObject("pos");
                    check(Math.abs(p.get("x").getAsDouble() - hover.getX() - 0.5) < 0.5 && Math.abs(p.get("y").getAsDouble() - hover.getY()) < 0.8, "there: " + r);
                })
                .call("action.fly_to", at(ground, name, "land", true), r -> {
                    JsonObject o = result(r);
                    check(!o.get("flying").getAsBoolean() && Math.abs(o.getAsJsonObject("pos").get("y").getAsDouble() - ground.getY()) < 0.01, "landed: " + r);
                })
                .call("action.move_to", at(h.absolutePos(new BlockPos(5, 2, 5)), name), r -> check(result(r).get("arrived").getAsBoolean(), "walks again: " + r));
        finish(s, h, name);
    }

    /** A dead bot says so, instead of whatever its task stumbles over first. */
    @GameTest(template = "floor_8", timeoutTicks = 400, batch = "flight")
    public static void deadPlayersSayTheyAreDead(GameTestHelper h) {
        String name = "AllayGhost";
        Script s = spawn(h, name, new BlockPos(2, 2, 2), "survival")
                .run("die", () -> bot(h, name).kill())
                .call("action.move_to", at(h.absolutePos(new BlockPos(6, 2, 6)), name), r -> failure(r, "dead"));
        finish(s, h, name);
    }

    /**
     * On a client a menu first shows a guess. This one is wrong, and the correction arrives 8 ticks later: the report must
     * come after it.
     */
    @GameTest(template = "floor_8", timeoutTicks = 400, batch = "flight")
    public static void menuReportWaitsForTheServersCorrection(GameTestHelper h) {
        String name = "AllayLag";
        dev.allay.actor.tasks.MenuSettleTask[] task = {null};
        int[] tick = {0};
        Script s = spawn(h, name, new BlockPos(2, 2, 2), "survival", of(Items.COAL, 28));
        s.run("a click that the server takes back", () -> {
            ServerPlayer p = bot(h, name);
            var lagging = new dev.allay.server.ServerPlayerActor(p) {
                @Override
                public boolean isClientSide() {
                    return true;
                }

                @Override
                public int serverAnswerTicks() {
                    return 4;
                }
            };
            task[0] = new dev.allay.actor.tasks.MenuSettleTask(lagging, "menu_transfer", () -> p.getInventory().getItem(0).shrink(3),
                    () -> Json.obj("coal", p.getInventory().countItem(Items.COAL)));
            while (tick[0] < 200) {
                if (++tick[0] == 9) p.getInventory().setItem(0, of(Items.COAL, 28));
                if (task[0].tick(tick[0]) instanceof JsonObject o) {
                    check(o.get("coal").getAsInt() == 28, "reported the guess at tick " + tick[0] + ": " + o);
                    check(tick[0] < 40, "and not much later: " + tick[0]);
                    return;
                }
            }
            check(false, "never reported");
        });
        finish(s, h, name);
    }

    @GameTest(template = "floor_8", timeoutTicks = 400, batch = "flight")
    public static void survivalPlayerCannotFly(GameTestHelper h) {
        String name = "AllayWalker";
        Script s = spawn(h, name, new BlockPos(2, 2, 2), "survival")
                .call("player.state", Json.obj("actor", name), r -> check(!result(r).has("may_fly"), "no may_fly: " + r))
                .call("action.fly_to", at(h.absolutePos(new BlockPos(4, 4, 4)), name), r -> failure(r, "cannot_fly"));
        finish(s, h, name);
    }
}

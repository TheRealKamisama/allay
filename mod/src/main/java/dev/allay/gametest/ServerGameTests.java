package dev.allay.gametest;

import static dev.allay.gametest.BridgeGameTests.check;
import static dev.allay.gametest.BridgeGameTests.pos;
import static dev.allay.gametest.BridgeGameTests.result;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.allay.AllayMod;
import dev.allay.bridge.Json;
import dev.allay.server.ServerTunnel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** Server-mode tests: capability inspection, container search, admin commands and the tunnel's scope checks. */
@GameTestHolder(AllayMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ServerGameTests {

    @GameTest(template = "floor_8", timeoutTicks = 400)
    public static void inspectsContainersAndRunsCommands(GameTestHelper helper) {
        helper.setBlock(1, 2, 1, Blocks.CHEST);
        if (helper.getBlockEntity(new BlockPos(1, 2, 1)) instanceof ChestBlockEntity chest) {
            chest.setItem(3, new ItemStack(Items.REDSTONE, 20));
            chest.setItem(4, new ItemStack(Items.COPPER_INGOT, 5));
        }
        helper.setBlock(4, 2, 4, Blocks.FURNACE);
        if (helper.getBlockEntity(new BlockPos(4, 2, 4)) instanceof FurnaceBlockEntity furnace) {
            furnace.setItem(0, new ItemStack(Items.RAW_IRON, 3));
            furnace.setItem(1, new ItemStack(Items.COAL, 2));
        }
        var cow = helper.spawn(EntityType.COW, new BlockPos(6, 2, 6));
        BlockPos chestPos = helper.absolutePos(new BlockPos(1, 2, 1));
        BlockPos furnacePos = helper.absolutePos(new BlockPos(4, 2, 4));
        BlockPos center = helper.absolutePos(new BlockPos(3, 2, 3));

        new ActionGameTests.Script()
                .call("world.inspect", Json.obj("pos", pos(chestPos)), r -> {
                    JsonObject items = result(r).getAsJsonObject("items");
                    check(items.get("slots").getAsInt() == 27, "27 slots");
                    check(items.get("stacks").toString().contains("minecraft:redstone"), "redstone listed");
                })
                .call("world.inspect", Json.obj("pos", pos(furnacePos), "nbt", true), r -> {
                    JsonObject o = result(r);
                    check(o.getAsJsonObject("items").get("stacks").toString().contains("minecraft:raw_iron"), "furnace input");
                    check(o.has("nbt") && o.get("nbt").toString().contains("BurnTime"), "furnace nbt");
                    JsonObject adapter = o.getAsJsonObject("adapter");
                    check(adapter != null && adapter.get("id").getAsString().equals("minecraft:furnaces"), "built-in adapter");
                    check(adapter.getAsJsonObject("values").get("cook_total").getAsInt() == 200, "named nbt field");
                })
                .call("adapters.list", new JsonObject(), r -> check(result(r).getAsJsonArray("adapters").size() >= 2, "built-ins loaded"))
                .call("knowledge.sources", new JsonObject(), r -> check(result(r).has("total"), "knowledge index builds"))
                .call("knowledge.search", Json.obj("query", "anything"), r -> check(result(r).has("results"), "search answers"))
                .call("world.containers", Json.obj("center", pos(center), "radius", 8, "item", "copper_ingot"), r -> {
                    JsonObject o = result(r);
                    check(o.get("total").getAsInt() == 1, "only the chest holds copper");
                    check(o.getAsJsonArray("containers").get(0).getAsJsonObject().getAsJsonObject("items").get("minecraft:redstone").getAsInt() == 20, "totals");
                })
                .call("entity.inspect", () -> Json.obj("eid", cow.getId()), r -> {
                    check(result(r).get("nbt").toString().contains("Health"), "entity nbt");
                })
                .call("admin.command", Json.obj("command", "say allay-admin-check"), r -> {
                    check(result(r).get("success").getAsBoolean(), "command succeeded");
                })
                .call("admin.command", Json.obj("command", "definitely_not_a_command"), r -> {
                    check(!result(r).get("success").getAsBoolean(), "unknown command fails");
                })
                .await(helper);
    }

    /** A non-op player's tunnel session gets only the configured player scopes (read by default). */
    @GameTest(template = "floor_8", timeoutTicks = 400)
    public static void tunnelEnforcesServerScopes(GameTestHelper helper) {
        String name = "AllayTunnelT";
        Map<Integer, JsonObject> replies = new ConcurrentHashMap<>();
        BlockPos block = helper.absolutePos(new BlockPos(2, 1, 2));
        int[] phase = {0};
        helper.succeedWhen(() -> {
            var server = helper.getLevel().getServer();
            if (phase[0] == 0) {
                // A bot stands in for a connected player whose client runs Allay.
                dev.allay.server.bot.BotManager.spawn(dev.allay.server.ServerRuntime.get(), name, helper.getLevel(),
                        net.minecraft.world.phys.Vec3.atBottomCenterOf(helper.absolutePos(new BlockPos(3, 2, 3))), null);
                ServerPlayer p = server.getPlayerList().getPlayerByName(name);
                List<String> calls = List.of(
                        req(1, "world.inspect", Json.obj("pos", pos(block))),
                        req(2, "bot.spawn", Json.obj("name", "Sneaky")),
                        req(3, "admin.command", Json.obj("command", "op " + name)));
                for (String c : calls) {
                    ServerTunnel.handle(p, c, text -> {
                        JsonObject o = JsonParser.parseString(text).getAsJsonObject();
                        if (o.has("id") && o.get("id").isJsonPrimitive()) replies.put(o.get("id").getAsInt(), o);
                    });
                }
                phase[0] = 1;
            }
            if (replies.size() < 3) throw new GameTestAssertException("waiting for tunnel replies " + replies.keySet());
            check(replies.get(1).has("result"), "read allowed: " + replies.get(1));
            check(code(replies.get(2)) == -32001, "bot scope denied: " + replies.get(2));
            check(code(replies.get(3)) == -32001, "admin denied: " + replies.get(3));
            check(server.getPlayerList().getPlayerByName("Sneaky") == null, "no bot was spawned");
            ServerPlayer p = server.getPlayerList().getPlayerByName(name);
            check(p != null && !p.hasPermissions(2), "not opped");
            dev.allay.server.bot.BotManager.despawn(dev.allay.server.ServerRuntime.get(),
                    dev.allay.server.ServerRuntime.get().actorFor(p));
        });
    }

    private static String req(int id, String method, JsonObject params) {
        return Json.obj("jsonrpc", "2.0", "id", id, "method", method, "params", params).toString();
    }

    private static int code(JsonObject reply) {
        return reply.has("error") ? reply.getAsJsonObject("error").get("code").getAsInt() : 0;
    }
}

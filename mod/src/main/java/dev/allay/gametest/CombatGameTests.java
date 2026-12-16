package dev.allay.gametest;

import static dev.allay.gametest.BridgeGameTests.check;
import static dev.allay.gametest.BridgeGameTests.result;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.allay.AllayMod;
import dev.allay.bridge.Json;
import dev.allay.server.ServerPlayerActor;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** combat.* over the bridge: fights, interim reports, the guard, retreats, players as opponents, described weapons. */
@GameTestHolder(AllayMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class CombatGameTests {
    private static final String BATCH = "combat";

    private static JsonObject json(String s) {
        return JsonParser.parseString(s.replace('\'', '"')).getAsJsonObject();
    }

    /** A bot that has been in the world long enough to be hurt, in iron with sword and shield. */
    private static ServerPlayerActor fighter(Arena a, String name, double x, double z) {
        ServerPlayerActor bot = a.bot(name, x, z);
        Player p = bot.player();
        Arena.iron(p);
        Arena.give(p, Items.IRON_SWORD, 1, Items.COOKED_BEEF, 16);
        p.getInventory().offhand.set(0, new ItemStack(Items.SHIELD));
        return bot;
    }

    /** Runs {@code r} once, {@code ticks} after it was first reached. */
    private static Runnable after(GameTestHelper h, int ticks, Runnable r) {
        long[] since = {-1};
        return () -> {
            if (since[0] < 0) since[0] = h.getTick();
            if (h.getTick() - since[0] < ticks) throw new GameTestAssertException("waiting");
            r.run();
        };
    }

    private static String outcome(JsonObject res) {
        return result(res).get("outcome").getAsString();
    }

    @GameTest(template = "floor_32", timeoutTicks = 1600, batch = BATCH + "1")
    public static void scansFightsAndReports(GameTestHelper helper) {
        Arena a = new Arena(helper, 32);
        ServerPlayerActor bot = fighter(a, "AllayFightA", 16, 16);
        JsonObject who = Json.obj("actor", "AllayFightA");
        new ActionGameTests.Script()
                .run("mobs", after(helper, 65, () -> {
                    for (Mob m : a.ring(EntityType.ZOMBIE, 3, 8, 0)) m.setTarget(bot.player());
                }))
                .call("combat.scan", who, r -> {
                    check(result(r).getAsJsonArray("threats").size() == 3, "3 threats");
                    check(result(r).getAsJsonObject("odds").has("verdict"), "odds");
                })
                .call("combat.fight", Json.obj("actor", "AllayFightA", "report_after_s", 1), r -> check(outcome(r).equals("fighting"), "interim report"))
                .call("combat.adjust", Json.obj("actor", "AllayFightA", "tactic", json("{'crits': false, 'retreat_below': 0}")), r -> check(outcome(r).equals("fighting"), "adjusted"))
                .call("combat.adjust", Json.obj("actor", "AllayFightA", "tactic", json("{'stile': 'melee'}")), r -> check(r.has("error"), "unknown key refused"))
                .call("combat.status", Json.obj("actor", "AllayFightA", "wait_s", 60), r -> {
                    check(outcome(r).equals("cleared"), "cleared");
                    check(result(r).getAsJsonObject("kills").get("minecraft:zombie").getAsInt() == 3, "3 kills");
                })
                .call("combat.adjust", Json.obj("actor", "AllayFightA", "tactic", json("{'crits': true}")), r -> check(r.has("error"), "no fight to adjust"))
                .call("combat.fight", who, r -> check(r.has("error") && r.toString().contains("no_targets"), "nothing left"))
                .run("clean up", () -> a.remove("AllayFightA"))
                .await(helper);
    }

    @GameTest(template = "floor_32", timeoutTicks = 2000, batch = BATCH + "2")
    public static void guardPausesWorkAndGoesOn(GameTestHelper helper) {
        Arena a = new Arena(helper, 32);
        ServerPlayerActor bot = fighter(a, "AllayFightB", 4, 16);
        Arena.give(bot.player(), Items.STONE_PICKAXE, 1);
        // A wall across the way, so that the walk lasts until the zombie is there.
        BlockPos goal = helper.absolutePos(new BlockPos(28, 2, 16));
        new ActionGameTests.Script()
                .run("wait", after(helper, 65, () -> { }))
                .call("combat.guard", Json.obj("actor", "AllayFightB"), r -> check(result(r).get("on").getAsBoolean(), "on"))
                .run("zombie", () -> a.mob(EntityType.ZOMBIE, 16, 16).setTarget(bot.player()))
                .call("action.move_to", Json.obj("actor", "AllayFightB", "pos", BridgeGameTests.pos(goal)), r -> {
                    result(r);
                    check(bot.player().blockPosition().distSqr(goal) <= 4, "arrived");
                })
                .call("combat.status", Json.obj("actor", "AllayFightB"), r -> {
                    JsonObject last = result(r).getAsJsonObject("last_fight");
                    check(last != null && last.getAsJsonObject("kills").has("minecraft:zombie"), "the guard killed it");
                    check(last.get("cause").getAsString().equals("minecraft:zombie"), "cause");
                })
                .call("combat.guard", Json.obj("actor", "AllayFightB", "on", false), r -> check(!result(r).get("on").getAsBoolean(), "off"))
                .run("clean up", () -> a.remove("AllayFightB"))
                .await(helper);
    }

    @GameTest(template = "floor_32", timeoutTicks = 2400, batch = BATCH + "3")
    public static void fightsPlayersByNameAndGuardsAgainstThem(GameTestHelper helper) {
        Arena a = new Arena(helper, 32);
        ServerPlayerActor one = fighter(a, "AllayFightC", 10, 16), two = fighter(a, "AllayFightD", 20, 16);
        new ActionGameTests.Script()
                .run("wait", after(helper, 65, () -> { }))
                // Nobody attacked yet: without a name a player is no target.
                .call("combat.fight", Json.obj("actor", "AllayFightC"), r -> check(r.has("error"), "peaceful players are left alone"))
                .call("combat.guard", Json.obj("actor", "AllayFightD"), r -> check(result(r).get("on").getAsBoolean(), "on"))
                .call("combat.fight", Json.obj("actor", "AllayFightC", "names", Json.strings(List.of("AllayFightD")), "report_after_s", 60, "tactic", json("{'retreat_below': 0}")), r -> {
                    JsonObject o = result(r);
                    check(o.get("damage_dealt").getAsDouble() > 0, "attacked unprovoked");
                    check(o.get("damage_taken").getAsDouble() > 0, "the other one hit back");
                })
                .run("clean up", () -> {
                    a.remove("AllayFightC");
                    a.remove("AllayFightD");
                })
                .await(helper);
    }

    @GameTest(template = "floor_32", timeoutTicks = 2000, batch = BATCH + "4")
    public static void retreatsAndEquips(GameTestHelper helper) {
        Arena a = new Arena(helper, 32);
        ServerPlayerActor bot = a.bot("AllayFightE", 8, 8);
        Arena.give(bot.player(), Items.IRON_CHESTPLATE, 1, Items.LEATHER_CHESTPLATE, 1, Items.SHIELD, 1);
        JsonObject who = Json.obj("actor", "AllayFightE");
        new ActionGameTests.Script()
                .call("combat.equip", who, r -> {
                    ServerPlayer p = (ServerPlayer) bot.player();
                    check(p.getInventory().armor.get(2).is(Items.IRON_CHESTPLATE), "best chestplate");
                    check(p.getOffhandItem().is(Items.SHIELD), "shield");
                })
                .run("zombie", after(helper, 65, () -> a.mob(EntityType.ZOMBIE, 12, 12).setTarget(bot.player())))
                .call("combat.retreat", Json.obj("actor", "AllayFightE", "distance", 10), r -> {
                    String o = outcome(r);
                    // In a closed arena a zombie can follow for ever; getting away unhurt is what counts.
                    check(o.equals("safe") || o.equals("could_not_escape"), "outcome");
                    check(bot.player().getHealth() > 14, "hardly hurt");
                })
                .run("clean up", () -> a.remove("AllayFightE"))
                .await(helper);
    }

    /** A snowball stands in for a modded weapon: nothing about the item says that it shoots. */
    @GameTest(template = "floor_32", timeoutTicks = 1600, batch = BATCH + "5")
    public static void usesAWeaponTheAgentDescribed(GameTestHelper helper) {
        Arena a = new Arena(helper, 32);
        ServerPlayerActor bot = a.bot("AllayFightF", 6, 16);
        Arena.give(bot.player(), Items.SNOWBALL, 16, Items.SNOWBALL, 16, Items.SNOWBALL, 16);
        for (int z = 1; z < 31; z++) helper.setBlock(12, 2, z, Blocks.WATER);
        JsonObject tactic = json("{'ranged_weapon': 'minecraft:snowball', 'style': 'ranged'}");
        JsonObject profile = json("{'use': 'click', 'cooldown_ticks': 5, 'range': 24, 'damage': 3, 'no_ammo': true}");
        new ActionGameTests.Script()
                .run("blaze", after(helper, 65, () -> {
                    Mob m = a.mob(EntityType.BLAZE, 20, 16);
                    m.setNoAi(true);
                }))
                .call("combat.fight", Json.obj("actor", "AllayFightF", "tactic", tactic, "weapon_profile", profile, "report_after_s", 60), r -> {
                    JsonObject o = result(r);
                    check(o.get("outcome").getAsString().equals("cleared"), "cleared");
                    check(o.getAsJsonArray("used").toString().contains("snowball"), "with snowballs");
                })
                .call("combat.tactics", new JsonObject(), r -> {
                    JsonArray t = result(r).getAsJsonArray("tactics");
                    check(t.size() > 5 && !result(r).has("errors"), "presets load");
                })
                .run("clean up", () -> a.remove("AllayFightF"))
                .await(helper);
    }
}

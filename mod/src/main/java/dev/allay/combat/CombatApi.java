package dev.allay.combat;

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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.neoforged.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;

/** combat.*: fights that run by themselves at game speed, under a strategy the agent sets. */
public final class CombatApi {
    private CombatApi() {}

    private static final String TACTIC = "How to fight, over the preset for each mob. Keys: style (auto | melee | hit_and_run | ranged | defend = "
            + "only shield, dodge and get away), weapon and ranged_weapon (item spec; 'hand'), distance [min,max] to keep when shooting, strafe, crits, "
            + "shield, dodge (booleans), heal_below and retreat_below (fractions of health; retreat_below 0 = never retreat), focus (entity types to "
            + "kill first), abilities [{item or key, when, every_s, hold_ticks, aim: target|up|down|away}] and phases [{when, set: {tactic keys}}]. "
            + "'when' holds if all of these do: health_below/above, target_health_below/above (fractions), distance_below/above, threats_at_least, "
            + "incoming_projectile, target_using_item, target_on_ground, after_s, target_pose, target_data {index: value} (from a report's "
            + "target_changes), missing_effect, target_missing_effect (effect ids).";
    private static final String PROFILE = "How to use a modded weapon the game does not describe, for the one named in tactic.ranged_weapon or tactic.weapon: use (click = one "
            + "right click per shot | draw = hold and release | crossbow | hold = keep holding | key = press the binding in 'key', client only | melee), "
            + "draw_ticks, cooldown_ticks, range, damage, speed and gravity of the projectile (blocks/tick; speed 0 = instant beam; normally learned by "
            + "watching the first shots), no_ammo (true if it needs no arrows). item_info shows its tooltip.";

    private static Schema target(Schema s) {
        return s.opt("eids", Schema.array(Schema.integer()), "Fight these entities (from combat_scan or world_entities), mobs or players")
                .opt("names", Schema.array(Schema.str()), "Fight these players, by name")
                .opt("types", Schema.array(Schema.str()), "Fight every entity of these types within radius: id, 'mod:*' or part of the name, "
                        + "e.g. ['zombie'], ['player']");
    }

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("combat.scan")
                .actor()
                .desc("Look before a fight: hostile mobs and players who attacked you (with health, armor, damage, boss/elite marks and the preset tactic "
                        + "and notes for each), your weapons ranked by damage against the target, shield and healing supplies, and an estimate "
                        + "of who wins ('odds'). 'maybe_weapons' are modded items that do something on right click: read item_info, then tell "
                        + "combat_fight how to use them with weapon_profile.")
                .params(Schema.object()
                        .opt("radius", Schema.number(4, 64, 24), "How far to look")
                        .opt("eid", Schema.integer(), "Judge this entity, hostile or not (a player, a boss still asleep)")
                        .opt("limit", Schema.integer(1, 40, 12), "Max threats listed"))
                .handler(CombatApi::scan));

        r.register(RpcMethod.<Ctx>builder("combat.fight")
                .scope(Scope.ACT)
                .actor()
                .desc("Fight until it is over, with reflexes you do not have: picks weapons, keeps the right distance, times hits and critical "
                        + "jumps, raises the shield against arrows and between swings, leads ranged shots, gets out of explosions, heals, and "
                        + "retreats when health runs low. Without a target it fights everything hostile within radius (players only if they "
                        + "attacked you); name mobs or players with eids, names or types to attack them. Returns the result, or after "
                        + "report_after_s an interim report while the fight GOES ON by itself: then use combat_status to wait, combat_adjust to "
                        + "change the tactic, action_stop to end it. Any other action also ends it. outcome: cleared, target_dead, retreated, "
                        + "could_not_escape, unreachable, no_damage, time_up, safe, died. Tough fights report hurt_log (what hit you, when, from how far) and "
                        + "target_changes (the mob's synced state before its attacks) to build phases and abilities from.")
                .params(target(Schema.object())
                        .opt("radius", Schema.number(2, 48, 16), "How far to look for targets when none is named")
                        .opt("tactic", Schema.anyObject(), TACTIC)
                        .opt("weapon_profile", Schema.anyObject(), PROFILE)
                        .opt("leash", Schema.number(4, 128, 32), "How far from the start to follow")
                        .opt("max_s", Schema.integer(5, 600, 120), "End the fight after this long")
                        .opt("report_after_s", Schema.integer(1, 120, 20), "Return by then at the latest, with the fight still running"))
                .isLong()
                .handler(CombatApi::fight));

        r.register(RpcMethod.<Ctx>builder("combat.status")
                .actor()
                .desc("The running fight (also one the guard began), or the last one's result. wait_s waits for the fight to end, at most that long.")
                .params(Schema.object().opt("wait_s", Schema.integer(0, 120, 0), "Wait up to this long for the end"))
                .isLong()
                .handler(c -> {
                    Actor a = c.actor();
                    FightTask f = Combat.running(a);
                    if (f != null) return f.report(20 * c.p().integer("wait_s", 0, 0, 120));
                    Combat combat = Combat.of(a);
                    JsonObject o = Json.obj("fighting", false, "guard", combat.describeGuard());
                    if (combat.lastReport != null) o.add("last_fight", combat.lastReport);
                    return o;
                }));

        r.register(RpcMethod.<Ctx>builder("combat.adjust")
                .scope(Scope.ACT)
                .actor()
                .desc("Change the running fight without stopping it: the given tactic keys replace earlier ones (e.g. {\"style\": \"ranged\"} or "
                        + "{\"retreat_below\": 0.5}), eids switches the target. Returns the report so far.")
                .params(Schema.object()
                        .opt("tactic", Schema.anyObject(), "Tactic keys to change, see combat_fight")
                        .opt("eids", Schema.array(Schema.integer()), "New targets"))
                .handler(c -> {
                    FightTask f = Combat.running(c.actor());
                    if (f == null) throw RpcException.failed("no_fight", "no fight is running; start one with combat_fight");
                    f.adjust(c.p().optObj("tactic"), c.p().has("eids") ? ints(c, "eids") : null);
                    return f.report();
                }));

        r.register(RpcMethod.<Ctx>builder("combat.retreat")
                .scope(Scope.ACT)
                .actor()
                .desc("Run from everything hostile (and from players who attacked), shielding and healing on the way, until nothing is within distance and "
                        + "health is up or stops rising. Outcome safe or could_not_escape.")
                .params(Schema.object().opt("distance", Schema.number(6, 40, 16), "How far is safe"))
                .isLong()
                .handler(c -> {
                    FightTask.Order o = new FightTask.Order();
                    o.flee = true;
                    o.fleeDistance = c.p().number("distance", 16);
                    o.leash = 200;
                    o.maxTicks = 20 * 60;
                    return start(c, o, 60);
                }));

        r.register(RpcMethod.<Ctx>builder("combat.guard")
                .scope(Scope.ACT)
                .actor()
                .desc("Defend yourself automatically between and during your calls, because attacks do not wait for your next message: when a "
                        + "mob comes for you or a player attacks, walking, mining and collecting are paused, the attacker is fought with the "
                        + "same reflexes as combat_fight, and the work goes on afterwards. Against players: fight_back (a first light hit is "
                        + "answered with the shield only, in case it was an accident; trusted players are never hit back), defend (shield and get away, never "
                        + "hit) or ignore. Stays on until on=false or you disconnect. What it did arrives as an ALERT and in combat_status. Turn it on before mining, "
                        + "exploring or building at night.")
                .params(Schema.object()
                        .opt("on", Schema.bool(true), "Turn it on (again: with new settings) or off")
                        .opt("radius", Schema.number(3, 24, 8), "Engage mobs that are after you within this distance")
                        .opt("players", Schema.choice("fight_back", "fight_back", "defend", "ignore"), "Against players who attack you")
                        .opt("interrupt_work", Schema.bool(true), "Also pause running actions; false: only defend while idle")
                        .opt("tactic", Schema.anyObject(), "Tactic keys as in combat_fight"))
                .handler(CombatApi::guard));

        r.register(RpcMethod.<Ctx>builder("combat.equip")
                .scope(Scope.ACT)
                .actor()
                .desc("Put on the best armor from the inventory, and a shield (or totem) in a free off hand. Worn items without any armor value (elytra, jetpacks) stay on.")
                .handler(c -> Supplies.equipBest(c.actor())));

        r.register(RpcMethod.<Ctx>builder("combat.tactics")
                .need(RpcMethod.Need.NONE)
                .desc("Preset tactics per mob and weapon profiles in use. Once a tactic or profile works for a modded boss or weapon, save it as JSON in "
                        + "config/allaymcp/combat/ ({\"tactics\": [{id, match, tactic}], \"weapons\": [{items, use, ...}]}), then reload=true: "
                        + "combat_fight and the guard then use it by themselves.")
                .params(Schema.object().opt("reload", Schema.bool(false), "Re-read the files first"))
                .handler(c -> {
                    if (c.p().bool("reload", false)) CombatData.reload(FMLPaths.CONFIGDIR.get());
                    JsonArray tactics = new JsonArray(), weapons = new JsonArray();
                    for (CombatData.Preset p : CombatData.presets()) {
                        tactics.add(Json.obj("id", p.id(), "match", Json.strings(p.match()), "tactic", p.tactic(), "origin", p.origin()));
                    }
                    for (CombatData.Profile w : CombatData.profiles()) weapons.add(Json.obj("items", Json.strings(w.items()), "use", w.use(), "origin", w.origin()));
                    JsonObject o = Json.obj("tactics", tactics, "weapons", weapons);
                    if (!CombatData.errors().isEmpty()) o.add("errors", Json.strings(CombatData.errors()));
                    return o;
                }));
    }

    private static List<Integer> ints(Ctx c, String name) {
        List<Integer> out = new ArrayList<>();
        try {
            for (var e : c.p().arr(name)) out.add(e.getAsInt());
        } catch (RuntimeException e) {
            throw RpcException.invalidParams("'" + name + "' must be a list of entity ids");
        }
        return out;
    }

    private static Object fight(Ctx c) {
        Actor a = c.actor();
        FightTask.Order o = new FightTask.Order();
        if (c.p().has("eids")) o.eids = new LinkedHashSet<>(ints(c, "eids"));
        if (o.eids.contains(a.player().getId())) throw RpcException.invalidParams("that is your own entity id");
        Set<String> names = new HashSet<>();
        for (String n : c.p().strings("names")) names.add(n.toLowerCase());
        o.names = names;
        o.types = c.p().strings("types").stream().map(String::toLowerCase).toList();
        o.radius = Math.clamp(c.p().number("radius", 16), 2, 48);
        o.leash = Math.clamp(c.p().number("leash", 32), 4, 128);
        int seconds = c.p().integer("max_s", 120, 5, 600);
        o.maxTicks = seconds * 20;
        if (c.p().has("tactic")) o.tactic = c.p().obj("tactic");
        if (c.p().has("weapon_profile")) {
            if (!o.tactic.has("weapon") && !o.tactic.has("ranged_weapon")) {
                throw RpcException.invalidParams("weapon_profile describes the weapon named in tactic.ranged_weapon (or tactic.weapon): name it there");
            }
            o.weaponProfile = CombatData.profile(c.p().obj("weapon_profile"), "this call");
        }
        return start(c, o, c.p().integer("report_after_s", 20, 1, 120));
    }

    /** Runs the fight and answers when it ends, or with an interim report after {@code reportAfter} seconds while it goes on. */
    private static Object start(Ctx c, FightTask.Order o, int reportAfter) {
        Actor a = c.actor();
        Combat combat = Combat.of(a);
        FightTask task = new FightTask(a, o);
        CompletableFuture<Object> end = a.tasks().start(task, o.maxTicks / 20.0 + 10);
        CompletableFuture<Object> answer = task.report(reportAfter * 20);
        end.whenComplete((v, e) -> {
            if (v instanceof JsonObject report) combat.lastReport = report;
            task.finished(e);
        });
        answer.whenComplete((v, e) -> {
            if (answer.isCancelled()) end.cancel(false);
        });
        return answer;
    }

    private static Object guard(Ctx c) {
        Combat combat = Combat.of(c.actor());
        if (!c.p().bool("on", true)) {
            combat.setGuard(null);
            return combat.describeGuard();
        }
        if (!c.actor().canMove()) throw RpcException.unavailable("this actor cannot be moved from here; use the client bridge or a bot");
        JsonObject tactic = c.p().has("tactic") ? c.p().obj("tactic") : new JsonObject();
        Tactic.parse(tactic);
        String players = c.p().str("players", "fight_back");
        if (!Set.of("fight_back", "defend", "ignore").contains(players)) throw RpcException.invalidParams("players must be fight_back, defend or ignore");
        combat.setGuard(new Combat.Guard(Math.clamp(c.p().number("radius", 8), 3, 24), tactic, players, c.p().bool("interrupt_work", true)));
        return combat.describeGuard();
    }

    // ---- scan -----------------------------------------------------------------------------------------------------

    private static Object scan(Ctx c) {
        Actor a = c.actor();
        Player p = a.player();
        Combat.of(a); // from now on remembers which players attack
        double radius = Math.clamp(c.p().number("radius", 24), 4, 64);
        List<Entity> threats = Threats.hostiles(p, radius);
        Entity main = null;
        if (c.p().has("eid")) {
            main = c.level().getEntity(c.p().integer("eid"));
            if (main == null || main == p) throw RpcException.failed("no_entity", "no such entity nearby");
            threats.remove(main);
            threats.add(0, main);
        } else if (!threats.isEmpty()) {
            main = threats.get(0);
            for (Entity e : threats) if (Threats.boss(e)) main = e;
        }
        JsonObject o = new JsonObject();
        JsonArray list = new JsonArray();
        Set<String> noted = new HashSet<>();
        for (Entity e : threats.subList(0, Math.min(c.p().integer("limit", 12, 1, 40), threats.size()))) {
            JsonObject d = Threats.describe(p, e);
            CombatData.Preset preset = CombatData.presetFor(Threats.type(e));
            if (preset != null) {
                d.addProperty("tactic", preset.id());
                if (noted.add(preset.id()) && preset.tactic().has("notes")) d.add("notes", preset.tactic().get("notes"));
            }
            if (Threats.boss(e) || Threats.elite(e)) {
                JsonObject data = new JsonObject();
                Threats.signals(e).forEach(data::addProperty);
                if (data.size() > 0) d.add("target_data", data);
            }
            list.add(d);
        }
        o.add("threats", list);
        if (threats.size() > list.size()) o.addProperty("threats_total", threats.size());
        JsonArray incoming = new JsonArray();
        Threats.Incoming in = Threats.incoming(p, 40);
        if (in != null) incoming.add(Json.obj("type", Threats.type(in.projectile()), "arrives_in_ticks", (int) in.ticks()));
        if (!incoming.isEmpty()) o.add("incoming", incoming);

        List<Weapons.Weapon> arms = Weapons.all(p, main, null, null);
        JsonArray weapons = new JsonArray();
        for (Weapons.Weapon w : arms.subList(0, Math.min(8, arms.size()))) weapons.add(w.toJson());
        JsonObject you = new JsonObject();
        you.addProperty("health", Ser.round(p.getHealth()) + "/" + Ser.round(p.getMaxHealth()));
        you.addProperty("armor", p.getArmorValue());
        you.add("weapons", weapons);
        List<String> maybe = Weapons.unknown(p, arms);
        if (!maybe.isEmpty()) you.add("maybe_weapons", Json.strings(maybe));
        you.add("supplies", Supplies.summary(a));
        o.add("you", you);
        if (main != null) o.add("odds", odds(p, main, threats, arms));
        return o;
    }

    /** A rough comparison of how long each side lasts if both just trade hits. Skill, shields and tricks are left out. */
    private static @Nullable JsonObject odds(Player p, Entity main, List<Entity> threats, List<Weapons.Weapon> arms) {
        double mine = 0;
        for (Weapons.Weapon w : arms) {
            if (w.damage() <= 0 || !w.loaded()) continue;
            mine = Math.max(mine, w.perSecond() / w.damage() * Weapons.againstArmor(w.damage(), main));
        }
        double health = 0, hurt = 0;
        boolean unknown = false;
        for (Entity e : threats) {
            if (e != main && (e.distanceTo(p) > 16 || !Threats.engaged(p, e))) continue;
            if (e instanceof LivingEntity le) health += le.getHealth();
            double d = Threats.attackDamage(e);
            if (e instanceof net.minecraft.world.entity.monster.Creeper) d = 20;
            else if (Threats.shoots(e)) d = Math.max(d, 4);
            unknown |= d == 0;
            hurt += Weapons.afterArmor(d, p.getArmorValue(), p.getAttributeValue(Attributes.ARMOR_TOUGHNESS)) / 1.5;
        }
        double kill = mine <= 0 ? 999 : health / mine, last = hurt <= 0 ? 999 : p.getHealth() / hurt, ratio = last / Math.max(0.1, kill);
        JsonObject o = Json.obj("verdict", ratio > 3 ? "good" : ratio > 1 ? "fair" : ratio > 0.4 ? "risky" : "bad",
                "seconds_to_kill", (int) Math.min(999, Math.ceil(kill)), "seconds_you_last", (int) Math.min(999, Math.floor(last)));
        if (unknown) o.addProperty("note", "some enemies do not tell their damage (special attacks): treat this as optimistic");
        return o;
    }
}

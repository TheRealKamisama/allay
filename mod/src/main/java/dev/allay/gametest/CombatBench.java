package dev.allay.gametest;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.AllayMod;
import dev.allay.actor.TaskRunner;
import dev.allay.actor.tasks.AttackTask;
import dev.allay.bridge.Json;
import dev.allay.combat.Combat;
import dev.allay.combat.FightTask;
import dev.allay.server.ServerPlayerActor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestGenerator;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.TestFunction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Not tests but measurements, to tune the combat engine by: every scenario is fought several times by combat.fight and by a
 * baseline that hits the nearest enemy with action.attack, as an agent had to before. Only with
 * {@code ./gradlew runGameTestServer -PcombatBench=all}; results go to the log and {@code run/combat-bench.json}.
 */
@GameTestHolder(AllayMod.MOD_ID)
public final class CombatBench {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/bench");
    private static final int SIZE = 32, LIMIT = 20 * 240;
    private static final String NAME = "BenchBot", RIVAL = "BenchRival";

    /** @param enemies puts the enemies in place and returns them, given the round's number */
    private record Scenario(String name, Consumer<Player> gear, Enemies enemies) {}

    private interface Enemies {
        List<? extends LivingEntity> place(Arena a, double turn);
    }

    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario("zombie_x1_stone_sword", p -> Arena.give(p, Items.STONE_SWORD, 1), (a, t) -> a.ring(EntityType.ZOMBIE, 1, 8, t)),
            new Scenario("zombies_x5_iron", CombatBench::ironKit, (a, t) -> a.ring(EntityType.ZOMBIE, 5, 9, t)),
            new Scenario("swarm_zombies_x12_iron", CombatBench::ironKit, (a, t) -> a.ring(EntityType.ZOMBIE, 12, 11, t)),
            new Scenario("swarm_zombies_x20_diamond", CombatBench::diamondKit, (a, t) -> a.ring(EntityType.ZOMBIE, 20, 12, t)),
            new Scenario("swarm_mixed_x12_iron_bow", CombatBench::ironBowKit, (a, t) -> {
                List<LivingEntity> l = new ArrayList<>(a.ring(EntityType.ZOMBIE, 5, 9, t));
                l.addAll(a.ring(EntityType.SKELETON, 3, 12, t + 1));
                l.addAll(a.ring(EntityType.SPIDER, 2, 10, t + 2));
                l.addAll(a.ring(EntityType.CREEPER, 2, 11, t + 0.5));
                return l;
            }),
            new Scenario("spiders_x6_iron", CombatBench::ironKit, (a, t) -> a.ring(EntityType.SPIDER, 6, 10, t)),
            new Scenario("skeletons_x4_iron", CombatBench::ironKit, (a, t) -> a.ring(EntityType.SKELETON, 4, 11, t)),
            new Scenario("creepers_x3_iron_sword", p -> {
                Arena.iron(p);
                Arena.give(p, Items.IRON_SWORD, 1);
            }, (a, t) -> a.ring(EntityType.CREEPER, 3, 10, t)),
            new Scenario("vindicators_x2_iron_bow", CombatBench::ironBowKit, (a, t) -> a.ring(EntityType.VINDICATOR, 2, 11, t)),
            new Scenario("elite_zombie_iron_bow", CombatBench::ironBowKit, (a, t) -> {
                List<? extends Mob> l = a.ring(EntityType.ZOMBIE, 1, 11, t);
                boost(l.get(0), 120, 10, 0.3);
                return l;
            }),
            new Scenario("boss_300hp_diamond_bow", p -> {
                diamondKit(p);
                Arena.give(p, Items.BOW, 1, Items.ARROW, 64, Items.ARROW, 64);
            }, (a, t) -> {
                List<? extends Mob> l = a.ring(EntityType.HUSK, 1, 11, t);
                boost(l.get(0), 300, 16, 0.32);
                l.get(0).getAttribute(Attributes.KNOCKBACK_RESISTANCE).setBaseValue(0.8);
                return l;
            }),
            new Scenario("player_equal_iron", CombatBench::ironKit, (a, t) -> {
                ServerPlayerActor rival = a.bot(RIVAL, SIZE / 2.0 + 9 * Math.cos(t), SIZE / 2.0 + 9 * Math.sin(t));
                ironKit(rival.player());
                return List.of(rival.player());
            }));

    /**
     * A fight against another mod's mob, with its jars in run/mods: {@code -PcombatBench=modded -PcombatMob=somemod:boss
     * -PcombatGear=somemod:sword,somemod:staff}, on top of the diamond kit with a bow.
     */
    private static List<Scenario> modded() {
        String mob = System.getProperty("allay.combatMob", "");
        if (mob.isEmpty()) return List.of();
        return List.of(new Scenario("modded", p -> {
            for (String id : System.getProperty("allay.combatGear", "").split(",")) {
                if (!id.isBlank()) Arena.give(p, BuiltInRegistries.ITEM.get(ResourceLocation.parse(id.trim())), 1);
            }
            diamondKit(p);
            Arena.give(p, Items.BOW, 1, Items.ARROW, 64, Items.ARROW, 64);
        }, (a, t) -> {
            @SuppressWarnings("unchecked")
            EntityType<? extends Mob> type = (EntityType<? extends Mob>) BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse(mob));
            return a.ring(type, 1, 11, t);
        }));
    }

    private static void boost(Mob m, double health, double damage, double speed) {
        m.getAttribute(Attributes.MAX_HEALTH).setBaseValue(health);
        m.setHealth((float) health);
        m.getAttribute(Attributes.ATTACK_DAMAGE).setBaseValue(damage);
        m.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(speed);
    }

    private static void ironKit(Player p) {
        Arena.iron(p);
        Arena.give(p, Items.IRON_SWORD, 1, Items.COOKED_BEEF, 16, Items.GOLDEN_APPLE, 2);
        p.getInventory().offhand.set(0, new net.minecraft.world.item.ItemStack(Items.SHIELD));
    }

    private static void ironBowKit(Player p) {
        ironKit(p);
        Arena.give(p, Items.BOW, 1, Items.ARROW, 64);
    }

    private static void diamondKit(Player p) {
        Arena.diamond(p);
        Arena.give(p, Items.DIAMOND_SWORD, 1, Items.COOKED_BEEF, 16, Items.GOLDEN_APPLE, 4);
        p.getInventory().offhand.set(0, new net.minecraft.world.item.ItemStack(Items.SHIELD));
    }

    private record Result(boolean won, boolean died, double seconds, double health, double killed, @Nullable JsonObject report) {}

    private static final Map<String, JsonObject> RESULTS = new LinkedHashMap<>();

    @GameTestGenerator
    public static Collection<TestFunction> scenarios() {
        List<TestFunction> out = new ArrayList<>();
        String only = System.getProperty("allay.combatBench");
        if (only == null) return out;
        int rounds = Integer.getInteger("allay.combatRounds", 6);
        List<Scenario> all = new ArrayList<>(SCENARIOS);
        all.addAll(modded());
        for (Scenario s : all) {
            for (boolean engine : new boolean[] {false, true}) {
                String id = s.name + (engine ? ".engine" : ".baseline");
                if (!only.equals("all") && !id.contains(only)) continue;
                // A batch each: scenarios next to one another would see each other's mobs.
                out.add(new TestFunction("bench_" + id, "bench." + id, "allaymcp:floor_32", (LIMIT + 60) * rounds + 200, 0, false,
                        h -> new Run(h, s, engine, rounds).start()));
            }
        }
        return out;
    }

    /** Plays one scenario's rounds one after another, advanced once per tick. */
    private static final class Run {
        final GameTestHelper helper;
        final Scenario scenario;
        final boolean engine;
        final int rounds;
        final Arena arena;
        final List<Result> results = new ArrayList<>();
        ServerPlayerActor bot;
        List<? extends LivingEntity> enemies = List.of();
        int count;
        int round;
        int tick = -1;
        int deadFor;
        JsonObject report;

        Run(GameTestHelper helper, Scenario scenario, boolean engine, int rounds) {
            this.helper = helper;
            this.scenario = scenario;
            this.engine = engine;
            this.rounds = rounds;
            this.arena = new Arena(helper, SIZE);
        }

        void start() {
            helper.succeedWhen(() -> {
                step();
                if (results.size() < rounds) throw new GameTestAssertException("round " + results.size() + " of " + rounds);
                write();
            });
        }

        void step() {
            if (results.size() >= rounds) return;
            if (tick < 0) {
                arena.clear();
                // Spread the starting angles instead of leaving them to chance.
                double turn = round * 2.399;
                bot = arena.bot(NAME, SIZE / 2.0, SIZE / 2.0);
                scenario.gear.accept(bot.player());
                // A fresh player cannot be hurt for three seconds: let that pass before the enemies come.
                tick = 0;
                report = null;
                deadFor = 0;
                enemies = List.of();
                this.turn = turn;
                return;
            }
            tick++;
            if (tick < 65) return;
            if (tick == 65) {
                bot.player().setHealth(bot.player().getMaxHealth());
                enemies = scenario.enemies.place(arena, turn);
                count = enemies.size();
                for (LivingEntity e : enemies) if (e instanceof Mob m) m.setTarget(bot.player());
                return;
            }
            boolean versus = !enemies.isEmpty() && enemies.get(0) instanceof Player;
            if (versus && tick < 130) {
                return;
            }
            int from = versus ? 130 : 66;
            List<? extends LivingEntity> alive = enemies.stream().filter(e -> e.isAlive() && !e.isDeadOrDying() && !e.isRemoved()).toList();
            boolean died = bot.player().isDeadOrDying();
            if (versus && !alive.isEmpty() && !died) hit(rival(), List.of(bot.player()));
            // The fight writes its last report a tick after the death.
            if (died && engine && report == null && deadFor++ < 5) return;
            if (alive.isEmpty() || died || tick - from > LIMIT || (engine && report != null && !bot.tasks().busy())) {
                JsonObject r = report;
                if (r == null && Combat.lastReport(bot) != null) r = Combat.lastReport(bot);
                results.add(new Result(alive.isEmpty() && !died, died, (tick - from) / 20.0, died ? 0 : bot.player().getHealth(),
                        (count - alive.size()) / (double) count, r));
                bot.tasks().cancel("round over");
                arena.remove(NAME);
                if (versus) arena.remove(RIVAL);
                arena.clear();
                round++;
                tick = -1;
                return;
            }
            if (!engine) {
                hit(bot, alive);
            } else if (tick == from) {
                FightTask.Order o = new FightTask.Order();
                o.radius = 48;
                o.maxTicks = LIMIT;
                o.tactic = com.google.gson.JsonParser.parseString(new String(java.util.Base64.getDecoder().decode(System.getProperty("allay.combatTactic", "e30=")), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
                if (versus) o.eids = new java.util.LinkedHashSet<>(List.of(alive.get(0).getId()));
                bot.tasks().start(new FightTask(bot, o), 130).whenComplete((v, e) -> {
                    report = v instanceof JsonObject j ? j : Json.obj("error", String.valueOf(e));
                });
            }
        }

        private double turn;

        private ServerPlayerActor rival() {
            return dev.allay.server.ServerRuntime.get().actors().get(enemies.get(0).getUUID());
        }

        /** The old way: walk to the nearest one and hit it on every full cooldown. Agents' thinking time is not even counted. */
        private static void hit(ServerPlayerActor who, List<? extends LivingEntity> targets) {
            TaskRunner t = who.tasks();
            if (t.current() != null || targets.isEmpty()) return;
            LivingEntity next = targets.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(who.player()))).get();
            // The best weapon is in the first slot of every kit.
            who.selectHotbar(0);
            t.start(new AttackTask(who, next.getId(), 50, true), 30).exceptionally(e -> null);
        }

        void write() {
            int n = results.size();
            double won = results.stream().filter(Result::won).count() / (double) n;
            double died = results.stream().filter(Result::died).count() / (double) n;
            JsonObject o = Json.obj("win_rate", won, "death_rate", died,
                    "avg_seconds", mean(r -> r.seconds), "avg_health_left", mean(r -> r.health), "avg_killed", mean(r -> r.killed));
            JsonArray reports = new JsonArray();
            for (Result r : results) if (r.report != null) reports.add(r.report);
            String id = scenario.name + (engine ? ".engine" : ".baseline");
            LOG.info(String.format(Locale.ROOT, "BENCH %-42s win %3.0f%%  died %3.0f%%  killed %3.0f%%  %5.1f s  health left %4.1f", id, won * 100, died * 100,
                    mean(r -> r.killed) * 100, mean(r -> r.seconds), mean(r -> r.health)));
            if (engine) {
                for (Result r : results) if (!r.won) LOG.info("BENCH   lost: {}", r.report);
                o.add("reports", reports);
            }
            RESULTS.put(id, o);
            try {
                JsonObject all = new JsonObject();
                RESULTS.forEach(all::add);
                Files.writeString(Path.of("combat-bench.json"), all.toString());
            } catch (java.io.IOException e) {
                LOG.warn("could not write the results", e);
            }
        }

        double mean(java.util.function.ToDoubleFunction<Result> f) {
            return Math.round(results.stream().mapToDouble(f).average().orElse(0) * 100) / 100.0;
        }
    }
}

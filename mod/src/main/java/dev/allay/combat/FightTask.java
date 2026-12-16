package dev.allay.combat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.actor.tasks.MoveTask;
import dev.allay.api.Lookup;
import dev.allay.api.Ser;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractHurtingProjectile;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Fights on its own, one decision per tick, because an agent that answers in seconds cannot. The agent chooses whom and how
 * ({@link Tactic}); this does what needs reflexes: spacing, timing hits, raising the shield, leading shots, stepping out of
 * explosions, healing, and running when it goes badly. It ends by itself and reports what happened, so that the agent can
 * adjust the tactic instead of the next swing.
 */
public final class FightTask implements TaskRunner.Task {

    /** Whom to fight and within which limits. */
    public static final class Order {
        /** These entities, or empty for what {@link #types} and {@link #radius} select. */
        public Set<Integer> eids = new LinkedHashSet<>();
        /** Entity type patterns; empty: everything hostile. */
        public List<String> types = List.of();
        public double radius = 16;
        /** How far from the starting point to follow an enemy. */
        public double leash = 32;
        public int maxTicks = 20 * 120;
        /** Tactic keys from the agent, over the preset of each mob. */
        public JsonObject tactic = new JsonObject();
        public CombatData.@Nullable Profile weaponProfile;
        /** Only get away and heal. */
        public boolean flee;
        public double fleeDistance = 16;
        /** Players to fight, by name (lower case); with {@link #types} "player", every one in the radius. */
        public Set<String> names = Set.of();
        /** Against players who attack and were not named: "fight_back", "defend" (never hit them) or "ignore". */
        public String players = "fight_back";
        /** Begun by the guard: a first light hit by a player is answered with the shield only. */
        public boolean byGuard;
    }

    private enum Using { NOTHING, SHIELD, EAT, DRAW, HOLD, ABILITY }

    /** What is remembered about an entity between ticks. */
    private static final class Track {
        final String type;
        float health = Float.NaN;
        boolean counted;
        final Deque<Vec3> path = new ArrayDeque<>();
        Map<String, String> signals = Map.of();
        String pose = "";
        boolean swinging;
        int swingTime;
        /** When it last struck, hit or miss: the arm's swing is shown to every client. */
        int struck = -100;
        int swingsAtMe;

        Track(String type) {
            this.type = type;
        }

        Vec3 velocity() {
            if (path.size() < 2) return Vec3.ZERO;
            return path.getLast().subtract(path.getFirst()).scale(1.0 / (path.size() - 1));
        }
    }

    private record Waiter(int untilTick, CompletableFuture<Object> future) {}

    private final Actor a;
    private final Order order;
    private final Vec3 anchor;
    private Player body;
    private JsonObject overrides;

    private int tick;
    private final Map<Integer, Track> tracks = new HashMap<>();
    private final Map<Integer, Integer> skipUntil = new HashMap<>();
    private List<Entity> threats = List.of();
    private @Nullable Entity target;
    private Tactic tactic;
    private String tacticKey = "";
    private String presetId = "";

    private Using using = Using.NOTHING;
    private int usingSince;
    private int shieldUntil = -1;
    private int abilityHold;
    private @Nullable MoveTask chase;
    private int chaseSince;
    private int chaseFails;
    private boolean kiting;
    private int kiteSince;
    /** How often this target made us run from it. */
    private int kites;
    private int parrySince = -1;
    private int circle = 1;
    private int lastTurn;

    private int lastHit = -100;
    private int jumpedAt = -100;
    private int lastShot = -100;
    private int lastRangedUse = -100;
    private int lastHeal = -100;
    private net.minecraft.world.item.Item meal = net.minecraft.world.item.Items.AIR;
    private int mealCount;
    private boolean shooting;
    private final Map<Integer, Integer> abilityUsed = new HashMap<>();
    /** Weapons that did nothing to the current kind of target, as "weapon>type". */
    private static final Map<String, Double> REACH = new java.util.concurrent.ConcurrentHashMap<>();
    private float worstHit;
    private final Set<String> useless = new HashSet<>();
    private int inVain;

    private boolean retreating;
    private int retreatSince;
    private float retreatHealth;
    private int safeSince = -1;

    // ---- report ----
    private float lastHealth = Float.NaN;
    private double dealt;
    private double taken;
    private int hits;
    private int crits;
    private int shots;
    private int shotsHit;
    private int blocks;
    private int healed;
    private int retreats;
    private final Map<String, Integer> kills = new TreeMap<>();
    private final Map<String, double[]> takenFrom = new LinkedHashMap<>();
    private final Set<String> used = new LinkedHashSet<>();
    private final Deque<JsonObject> hurtLog = new ArrayDeque<>();
    private final Deque<JsonObject> signalLog = new ArrayDeque<>();
    private int lastEnemyTick;
    private int lastProgress;
    private final List<String> notes = new ArrayList<>();
    private @Nullable String outcome;

    private final List<Waiter> waiters = new ArrayList<>();

    public FightTask(Actor a, Order order) {
        if (!a.canMove()) throw RpcException.unavailable("this actor cannot be moved from here, so it cannot fight; use the client bridge or a bot");
        this.a = a;
        this.order = order;
        this.body = a.player();
        this.anchor = body.position();
        this.overrides = order.tactic;
        this.tactic = Tactic.parse(overrides);
        if (tactic.weapon() != null) need(tactic.weapon());
        if (tactic.rangedWeapon() != null) need(tactic.rangedWeapon());
    }

    private void need(String item) {
        if (item.equals("hand")) return;
        if (Inv.find(a.player(), Lookup.items(List.of(item))) < 0) throw RpcException.failed("missing_item", "no " + item + " in the inventory");
    }

    @Override
    public String name() {
        return order.flee ? "retreat" : "fight";
    }

    @Override
    public String progress() {
        return (retreating ? "retreating, " : "") + hits + " hits, " + shots + " shots, " + kills.values().stream().mapToInt(i -> i).sum() + " kills"
                + (target != null ? ", on " + Threats.type(target) : "");
    }

    @Override
    public boolean guardsItself() {
        return true;
    }

    // ---- control from outside, on the game thread ----------------------------------------------------------------

    /** Changes the running fight: the given tactic keys replace the ones passed before. */
    public void adjust(@Nullable JsonObject changes, @Nullable List<Integer> eids) {
        if (changes != null) {
            JsonObject merged = Tactic.merge(overrides, changes);
            Tactic t = Tactic.parse(merged);
            if (changes.has("weapon")) need(t.weapon());
            if (changes.has("ranged_weapon")) need(t.rangedWeapon());
            overrides = merged;
            tacticKey = "";
            useless.clear();
            inVain = 0;
            if (changes.has("retreat_below")) retreating = false;
        }
        if (eids != null) {
            order.eids = new LinkedHashSet<>(eids);
            skipUntil.clear();
            target = null;
        }
        lastProgress = tick;
    }

    /** Completes with a report after {@code ticks}, or with the final one if the fight ends first. */
    public CompletableFuture<Object> report(int ticks) {
        CompletableFuture<Object> f = new CompletableFuture<>();
        if (outcome != null || ticks <= 0) f.complete(report());
        else waiters.add(new Waiter(tick + ticks, f));
        return f;
    }

    /** Ends every pending {@link #report(int)}: with the final report, or with the error that stopped the fight. */
    public void finished(@Nullable Throwable error) {
        for (Waiter w : waiters) {
            if (error != null) w.future.completeExceptionally(error);
            else w.future.complete(report());
        }
        waiters.clear();
    }

    // ---- the fight ------------------------------------------------------------------------------------------------

    @Override
    public @Nullable Object tick(int now) {
        tick = now;
        Player p = a.player();
        if (p.isDeadOrDying()) {
            sense(p);
            return end("died");
        }
        // With doImmediateRespawn a new body is there before a tick saw the old one dead. A change of dimension replaces it too.
        if (p != body) {
            if (body.isDeadOrDying()) return end("died");
            body = p;
        }
        sense(p);
        for (Iterator<Waiter> it = waiters.iterator(); it.hasNext(); ) {
            Waiter w = it.next();
            if (tick < w.untilTick) continue;
            it.remove();
            w.future.complete(report());
        }
        if (tick >= order.maxTicks) return end("time_up");
        if (p.isUnderWater() && p.getAirSupply() < p.getMaxAirSupply() / 4) {
            // The same limit as for other work: up first, whatever bites.
            letGo();
            a.move(1, 0, true, false, false);
            return null;
        }

        target = order.flee ? null : pick(p);
        if (target != null) lastEnemyTick = tick;
        resolve(p);
        watchShots(p);

        if (!retreating && (order.flee || p.getHealth() < tactic.retreatBelow() * p.getMaxHealth())) {
            retreating = true;
            retreats++;
            retreatSince = tick;
            retreatHealth = p.getHealth();
            safeSince = -1;
            letGo();
        }
        if (explosion(p)) return null;
        if (retreating) return retreat(p);
        if (target == null) {
            if (tick == 1) throw RpcException.failed("no_targets", nothingToFight());
            letGo();
            chase = null;
            a.stopMoving();
            // Drops of a kill, a slime's children or a second wave appear a moment later.
            return tick - lastEnemyTick > 25 ? end(order.eids.isEmpty() && order.names.isEmpty() || kills.isEmpty() ? "cleared" : "target_dead") : null;
        }
        boolean holdOff = holdOff(p);
        if (holdOff) lastProgress = tick;
        if (tick - lastProgress > 20 * 25) {
            notes.add("no damage done for 25 s: " + (useless.isEmpty() ? "could not get at the target" : "weapons without effect on it: " + String.join(", ", useless)));
            return end(useless.isEmpty() ? "unreachable" : "no_damage");
        }

        if (using == Using.EAT) {
            if (eating(p)) {
                backOff(p, 0.4);
                return null;
            }
            letGo();
        }
        if (projectiles(p)) return null;
        if (heal(p)) return null;
        if (abilities(p)) return null;
        if (holdOff) return defend(p);
        if (useRanged(p)) ranged(p);
        else melee(p);
        return null;
    }

    private String nothingToFight() {
        if (!order.eids.isEmpty()) return "none of these entities is alive and loaded (world_entities lists what is near)";
        if (!order.names.isEmpty()) return "no player named " + String.join(", ", order.names) + " within 64 blocks";
        return (order.types.isEmpty() ? "nothing hostile" : "no " + String.join(", ", order.types)) + " within " + (int) order.radius + " blocks";
    }

    // ---- perception -----------------------------------------------------------------------------------------------

    private Track track(Entity e) {
        return tracks.computeIfAbsent(e.getId(), k -> new Track(Threats.type(e)));
    }

    private void sense(Player p) {
        threats = Threats.hostiles(p, 24);
        if (target instanceof Player && target.isAlive() && !threats.contains(target) && target.distanceTo(p) < 24) threats.add(target);
        List<Entity> seen = new ArrayList<>(threats);
        for (int id : order.eids) {
            Entity e = a.level().getEntity(id);
            if (e != null && !seen.contains(e)) seen.add(e);
        }
        if (target != null && !seen.contains(target)) seen.add(target);
        // Those that died are no longer hostile: look at everything tracked once more to count them.
        for (int id : new ArrayList<>(tracks.keySet())) {
            Entity e = a.level().getEntity(id);
            if (e != null && !seen.contains(e)) seen.add(e);
        }
        for (Entity e : seen) {
            Track t = track(e);
            t.path.addLast(e.position());
            if (t.path.size() > 6) t.path.removeFirst();
            if (e instanceof LivingEntity le) {
                if (le.swinging && (!t.swinging || le.swingTime < t.swingTime)) {
                    t.struck = tick;
                    // Blows that the shield takes do no damage, but they are attacks all the same.
                    if (le.distanceTo(p) < 4.5 && le.getViewVector(1).dot(p.getEyePosition().subtract(le.getEyePosition()).normalize()) > 0.9) t.swingsAtMe++;
                }
                t.swinging = le.swinging;
                t.swingTime = le.swingTime;
                float h = le.getHealth();
                if (h < t.health - 0.001f && (tick - lastHit < 12 || tick - lastShot < 60 || using == Using.HOLD || le.getLastHurtByMob() == p)) {
                    dealt += t.health - h;
                    lastProgress = tick;
                    inVain = 0;
                    if (tick - lastHit > 3 && tick - lastShot < 60) shotsHit++;
                }
                t.health = h;
                if (le.isDeadOrDying() && !t.counted) {
                    t.counted = true;
                    kills.merge(t.type, 1, Integer::sum);
                    lastProgress = tick;
                }
            } else if (!e.isAlive() && !t.counted) {
                t.counted = true;
                kills.merge(t.type, 1, Integer::sum);
                lastProgress = tick;
            }
        }
        // Gone without dying in sight (exploded, killed at once on the server): count only what the server confirms.
        for (Iterator<Map.Entry<Integer, Track>> it = tracks.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (a.level().getEntity(e.getKey()) != null) continue;
            Track t = e.getValue();
            if (target != null && target.getId() == e.getKey() && target.getRemovalReason() == Entity.RemovalReason.KILLED && !t.counted) {
                kills.merge(t.type, 1, Integer::sum);
                lastProgress = tick;
            }
            it.remove();
        }
        signals();

        float h = p.getHealth();
        if (h < lastHealth - 0.01f) hurt(p, lastHealth - h);
        lastHealth = h;
    }

    /** Records changes in the target's own synced state: for a boss, the announcement of its attacks. */
    private void signals() {
        if (target == null || !target.isAlive()) return;
        Track t = track(target);
        Map<String, String> now = Threats.signals(target);
        String pose = Threats.pose(target);
        if (!now.equals(t.signals) || !pose.equals(t.pose)) {
            boolean first = t.pose.isEmpty();
            JsonObject change = new JsonObject();
            for (String k : now.keySet()) if (!now.get(k).equals(t.signals.get(k))) change.addProperty(k, now.get(k));
            for (String k : t.signals.keySet()) if (!now.containsKey(k)) change.addProperty(k, "default");
            if (!pose.equals(t.pose)) change.addProperty("pose", pose);
            t.signals = now;
            t.pose = pose;
            if (first) return;
            change.addProperty("t", seconds());
            signalLog.addLast(change);
            if (signalLog.size() > 24) signalLog.removeFirst();
        }
    }

    private double seconds() {
        return Math.round(tick / 2.0) / 10.0;
    }

    private void hurt(Player p, float amount) {
        taken += amount;
        var src = p.getLastDamageSource();
        Entity by = src == null ? null : src.getEntity();
        String from = src == null ? "unknown" : by == null ? src.getMsgId() : by instanceof Player pl ? "player " + pl.getGameProfile().getName()
                : Threats.type(by) + " (" + src.getMsgId() + ")";
        worstHit = Math.max(worstHit, amount);
        // Modded mobs reach much further than their size tells: remember from where each kind lands a blow.
        if (by instanceof Mob && src.getDirectEntity() == by && horizontal(p, by) < 7) REACH.merge(Threats.type(by), horizontal(p, by) + 0.2, Math::max);
        double[] sum = takenFrom.computeIfAbsent(from, k -> new double[2]);
        sum[0] += amount;
        sum[1]++;
        JsonObject o = Json.obj("t", seconds(), "amount", Ser.round(amount), "from", from);
        if (by != null) o.addProperty("distance", Ser.round(by.distanceTo(p)));
        if (by != null && by == target && !track(by).signals.isEmpty()) o.add("target_data", data(track(by).signals));
        if (by != null && by == target && !"standing".equals(Threats.pose(by))) o.addProperty("target_pose", Threats.pose(by));
        if (using == Using.SHIELD) o.addProperty("while_blocking", true);
        hurtLog.addLast(o);
        if (hurtLog.size() > 12) hurtLog.removeFirst();
    }

    private static JsonObject data(Map<String, String> m) {
        JsonObject o = new JsonObject();
        m.forEach(o::addProperty);
        return o;
    }

    // ---- choosing -------------------------------------------------------------------------------------------------

    private boolean wanted(Player p, Entity e) {
        if (e == p || !e.isAlive() || e.isRemoved()) return false;
        if (e instanceof Player other && !opponent(p, other)) return false;
        if (order.eids.contains(e.getId())) return true;
        if (e instanceof Player other && named(other)) return e.distanceTo(p) <= 64;
        if (Threats.owned(e)) return false;
        if (e.position().distanceTo(anchor) > order.leash) return false;
        if (!order.eids.isEmpty() || !order.names.isEmpty()) return false;
        if (e.distanceTo(p) > order.radius && e != target) return false;
        if (!order.types.isEmpty()) return (e instanceof LivingEntity || tactic.focus().contains(Threats.type(e))) && typeMatches(order.types, e);
        return Threats.hostile(p, e);
    }

    private boolean named(Player other) {
        return order.names.contains(other.getGameProfile().getName().toLowerCase());
    }

    /** Whether the agent chose this player as a target, as opposed to one who joined in by attacking. */
    private boolean chosen(Player other) {
        return order.eids.contains(other.getId()) || named(other) || (!order.types.isEmpty() && typeMatches(order.types, other));
    }

    /** Whether another player is dealt with: one the agent chose, or one who attacked (unless the user trusts them). */
    private boolean opponent(Player p, Player other) {
        if (other.isSpectator()) return false;
        return chosen(other) || (!order.players.equals("ignore") && Aggressors.is(p, other) && !Combat.trusted(a, other));
    }

    /** Whether this opponent is only to be held off: by choice, or because hitting it is pointless. */
    private boolean holdOff(Player p) {
        if (tactic.style() == Tactic.Style.DEFEND) return true;
        if (!(target instanceof Player other)) return false;
        if (other.isCreative()) return true;
        return !chosen(other) && (order.players.equals("defend") || (order.byGuard && !Aggressors.inEarnest(p, other) && track(other).swingsAtMe < 3));
    }

    static boolean typeMatches(List<String> specs, Entity e) {
        String id = Threats.type(e);
        for (String s : specs) if (CombatData.matches(List.of(s), id) || (!s.contains(":") && id.substring(id.indexOf(':') + 1).contains(s.toLowerCase()))) return true;
        return false;
    }

    private @Nullable Entity pick(Player p) {
        List<Entity> all = new ArrayList<>();
        AABB area = p.getBoundingBox().inflate(Math.max(order.radius, 8));
        for (int id : order.eids) {
            Entity e = a.level().getEntity(id);
            if (e != null && wanted(p, e)) all.add(e);
        }
        for (Player other : a.level().players()) if (named(other) && wanted(p, other)) all.add(other);
        if (order.eids.isEmpty() && order.names.isEmpty()) all.addAll(a.level().getEntities(p, area, e -> wanted(p, e)));
        if (target != null && !all.contains(target) && wanted(p, target)) all.add(target);
        // Whoever joins the fight and stands in reach gets hit too, whatever the order says.
        if (!all.isEmpty()) for (Entity e : threats) if (!all.contains(e) && e.distanceTo(p) < 4 && Threats.engaged(p, e) && !(e instanceof Player o && !opponent(p, o))) all.add(e);
        if (!tactic.focus().isEmpty() && !all.isEmpty()) {
            for (Entity e : a.level().getEntities(p, p.getBoundingBox().inflate(48), x -> x.isAlive() && typeMatches(tactic.focus(), x) && !(x instanceof Player))) {
                if (!all.contains(e)) all.add(e);
            }
        }
        Entity best = null;
        double bestScore = Double.MAX_VALUE;
        for (Entity e : all) {
            double s = e.distanceTo(p);
            if (e == target) s -= 3;
            if (!Threats.sees(p, e)) s += 6;
            if (typeMatches(tactic.focus(), e)) s -= 60;
            else if (order.eids.contains(e.getId())) s -= 4;
            if (e instanceof LivingEntity le) s += Math.min(4, le.getHealth() / 20);
            if (skipUntil.getOrDefault(e.getId(), 0) > tick) s += 100;
            CombatData.Preset preset = CombatData.presetFor(Threats.type(e));
            if (preset != null && order.eids.isEmpty() && preset.tactic().has("avoid") && preset.tactic().get("avoid").getAsBoolean()) s += 30;
            if (s < bestScore) {
                bestScore = s;
                best = e;
            }
        }
        if (best != target) {
            chase = null;
            chaseFails = 0;
            kiting = false;
            kites = 0;
            parrySince = -1;
            inVain = 0;
        }
        return best;
    }

    /** Layers defaults, the mob's preset, the agent's keys and the active phases; parsed again only when one of them changed. */
    private void resolve(Player p) {
        CombatData.Preset preset = target == null ? null : CombatData.presetFor(Threats.type(target));
        JsonObject base = Tactic.merge(preset == null ? new JsonObject() : preset.tactic(), overrides);
        presetId = preset == null ? "" : preset.id();
        StringBuilder key = new StringBuilder(presetId).append('|').append(overrides.hashCode());
        Tactic plain = key.toString().equals(tacticKey) ? tactic : Tactic.parse(base);
        List<Tactic.Phase> phases = plain.phases();
        if (!phases.isEmpty()) {
            When.Situation s = situation(p);
            for (int i = 0; i < phases.size(); i++) {
                if (!phases.get(i).when().holds(s)) continue;
                base = Tactic.merge(base, phases.get(i).set());
                key.append('+').append(i);
            }
        }
        if (key.toString().equals(tacticKey)) return;
        tactic = phases.isEmpty() ? plain : Tactic.parse(base);
        tacticKey = key.toString();
    }

    private When.Situation situation(Player p) {
        double targetHealth = target instanceof LivingEntity le ? le.getHealth() / Math.max(1, le.getMaxHealth()) : 1;
        return new When.Situation(p.getHealth() / p.getMaxHealth(), targetHealth, target == null ? 99 : target.distanceTo(p), threats.size(),
                Threats.incoming(p, 15) != null, target instanceof LivingEntity le && le.isUsingItem(), target == null || target.onGround(),
                tick / 20.0, target == null ? "" : Threats.pose(target), target == null ? Map.of() : Threats.signals(target),
                effects(p), target instanceof LivingEntity le ? effects(le) : Set.of());
    }

    private static Set<String> effects(LivingEntity e) {
        Set<String> s = new HashSet<>();
        for (MobEffectInstance i : e.getActiveEffects()) i.getEffect().unwrapKey().ifPresent(k -> s.add(k.location().toString()));
        return s;
    }

    // ---- hands ----------------------------------------------------------------------------------------------------

    /** Lets go of whatever is being used: lowers the shield, eases the bow (a drawn one would shoot: its slot is changed first). */
    private void letGo() {
        if (using == Using.NOTHING) return;
        if (using == Using.DRAW && a.player().isUsingItem()) {
            // Changing the slot cancels the draw without shooting, as when a player scrolls away.
            int sel = a.player().getInventory().selected;
            a.selectHotbar((sel + 1) % 9);
            a.player().stopUsingItem();
            a.holdUse(false);
            a.selectHotbar(sel);
        } else {
            a.holdUse(false);
        }
        using = Using.NOTHING;
        shieldUntil = -1;
    }

    private void begin(Using u) {
        using = u;
        usingSince = tick;
        a.holdUse(true);
    }

    /** Raises the shield towards {@code from} until the given tick. False if there is none ready. */
    private boolean raise(Player p, Vec3 from, int until) {
        if (!tactic.shield()) return false;
        ItemStack shield = Supplies.shield(a, true);
        if (shield == null || p.getCooldowns().isOnCooldown(shield.getItem())) return false;
        if (using != Using.SHIELD) {
            letGo();
            a.lookAt(from);
            a.useItem(InteractionHand.OFF_HAND);
            if (!p.isUsingItem()) return false;
            begin(Using.SHIELD);
            blocks++;
        }
        shieldUntil = Math.max(shieldUntil, until);
        return true;
    }

    private boolean hold(Player p, Weapons.Weapon w) {
        if (w.slot() < 0) return p.getMainHandItem().isEmpty() || Inv.emptyHand(a);
        ItemStack s = p.getInventory().getItem(w.slot());
        if (p.getMainHandItem() == s && !s.isEmpty()) return true;
        letGo();
        Inv.toHand(a, w.slot());
        return false; // the hand is full next tick; the attack strength starts anew
    }

    // ---- reflexes -------------------------------------------------------------------------------------------------

    /** Away from a swelling creeper, TNT, dragon breath: nothing else matters then. */
    private boolean explosion(Player p) {
        List<Entity> near = a.level().getEntities(p, p.getBoundingBox().inflate(12), e -> {
            double r = Threats.blastRadius(e);
            return r > 0 && e.distanceTo(p) < r;
        });
        if (near.isEmpty()) return false;
        Entity worst = near.get(0);
        for (Entity e : near) if (e.distanceTo(p) < worst.distanceTo(p)) worst = e;
        // Too late to run: a shield takes an explosion completely.
        if (Threats.swelling(worst) > 0.6 && worst.distanceTo(p) < 4.5 && raise(p, worst.getEyePosition(), tick + 4)) {
            a.lookAt(worst.getEyePosition());
            Vec3 w = worst.position();
            Steering.walk(a, Steering.choose(p, d -> away(p, w, d), 0.1), worst.getEyePosition(), false);
            return true;
        }
        if (using != Using.NOTHING) letGo();
        chase = null;
        Steering.Step s = Steering.choose(p, d -> {
            double v = 0;
            for (Entity e : near) v += away(p, e.position(), d);
            return v + crowd(p, d, 3, 0.5);
        }, 0.15);
        Steering.walk(a, s, s.still() ? worst.getEyePosition() : null, false);
        return true;
    }

    private static double away(Player p, Vec3 from, Vec3 d) {
        Vec3 f = p.position().subtract(from);
        double len = Math.sqrt(f.x * f.x + f.z * f.z);
        return len < 1e-3 ? 0 : (d.x * f.x + d.z * f.z) / len;
    }

    /** Shield or side step for what is flying at the player; a fireball in reach is hit back. */
    private boolean projectiles(Player p) {
        Threats.Incoming in = tactic.shield() || tactic.dodge() ? Threats.incoming(p, 14) : null;
        if (in != null && in.projectile() instanceof AbstractHurtingProjectile && in.projectile().isPickable()
                && p.canInteractWithEntity(in.projectile(), 0)) {
            letGo();
            a.lookAt(in.projectile().getBoundingBox().getCenter());
            a.attack(in.projectile());
            lastHit = tick;
            return true;
        }
        if (in != null && using != Using.DRAW && in.ticks() >= 2) {
            Vec3 from = in.projectile().position();
            if (raise(p, from, tick + (int) Math.ceil(in.ticks()) + 2)) {
                a.lookAt(from);
                a.stopMoving();
                return true;
            }
        }
        if (in != null && tactic.dodge()) {
            Vec3 v = in.velocity(), at = in.projectile().position();
            double t = Math.max(1, in.ticks());
            Steering.Step s = Steering.choose(p, d -> {
                Vec3 me = p.getBoundingBox().getCenter().add(d.scale(0.2 * t)), it = at.add(v.scale(t));
                return Math.min(1.5, Math.sqrt(Math.pow(me.x - it.x, 2) + Math.pow(me.z - it.z, 2)));
            }, 0);
            Vec3 face = target != null ? target.getEyePosition() : at;
            if (using == Using.DRAW) return false; // keep aiming; the shot's own strafing goes on
            Steering.walk(a, s, face, false);
            return true;
        }
        if (using == Using.SHIELD) {
            if (tick >= shieldUntil || !p.isUsingItem()) {
                letGo();
                return false;
            }
            Entity e = target != null ? target : threats.isEmpty() ? null : threats.get(0);
            if (e != null) a.lookAt(e.getEyePosition());
            return false;
        }
        return false;
    }

    private double nearestMelee(Player p) {
        double d = 99;
        for (Entity e : threats) if (!Threats.shoots(e) || e.distanceTo(p) < 4) d = Math.min(d, e.distanceTo(p));
        return d;
    }

    /** Eats or drinks when hurt and there is a moment for it. */
    private boolean heal(Player p) {
        float h = p.getHealth() / p.getMaxHealth();
        boolean urgent = urgent(p);
        if (tick - lastHeal < 60 || h >= tactic.healBelow() && !urgent || using == Using.DRAW) return false;
        int slot = Supplies.quickHeal(p);
        if (slot < 0 && p.getFoodData().getFoodLevel() < 18 && nearestMelee(p) > 8) slot = Supplies.food(p);
        if (slot < 0) return false;
        if (!urgent && nearestMelee(p) < 4 && h > tactic.retreatBelow() + 0.1) {
            // Make room first; give up on that when it does not work out.
            if (tick - lastHit < 60 && nearestMelee(p) < 2.5) return false;
            backOff(p, 1);
            return true;
        }
        return consume(p, slot);
    }

    /** Whether another hit or two like the worst one so far would be the end. What hits hard leaves no time to make room first. */
    private boolean urgent(Player p) {
        return worstHit >= 3 && p.getHealth() + p.getAbsorptionAmount() <= worstHit * 2;
    }

    private boolean consume(Player p, int slot) {
        letGo();
        lastHeal = tick;
        String id = Ser.id(p.getInventory().getItem(slot));
        if (!Supplies.consume(a, slot)) return false;
        healed++;
        used.add(id);
        begin(Using.EAT);
        meal = p.getUseItem().getItem();
        mealCount = p.getUseItem().getCount();
        return true;
    }

    /**
     * Whether the meal goes on. On a client the use key is still down when it is finished, and the game at once goes on with the
     * next piece or raises the shield: being busy with an item is not enough.
     */
    private boolean eating(Player p) {
        ItemStack s = p.getUseItem();
        return p.isUsingItem() && p.getUsedItemHand() == InteractionHand.MAIN_HAND && s.is(meal) && s.getCount() >= mealCount;
    }

    private boolean abilities(Player p) {
        if (using == Using.ABILITY) {
            if (tick - usingSince < abilityHold && p.isUsingItem()) {
                if (target != null) a.lookAt(target.getBoundingBox().getCenter());
                return true;
            }
            letGo();
        }
        if (tactic.abilities().isEmpty() || using == Using.DRAW) return false;
        When.Situation s = null;
        for (int i = 0; i < tactic.abilities().size(); i++) {
            Tactic.Ability ab = tactic.abilities().get(i);
            if (tick - abilityUsed.getOrDefault(i, -100000) < ab.everySeconds() * 20) continue;
            if (s == null) s = situation(p);
            if (!ab.when().holds(s)) continue;
            if (ab.item() != null) {
                int slot = Inv.find(p, Lookup.items(List.of(ab.item())));
                if (slot < 0 || p.getCooldowns().isOnCooldown(p.getInventory().getItem(slot).getItem())) continue;
                letGo();
                aim(p, ab.aim());
                abilityUsed.put(i, tick);
                used.add(Ser.id(p.getInventory().getItem(slot)));
                Inv.toHand(a, slot);
                a.useItem(InteractionHand.MAIN_HAND);
                if (p.isUsingItem()) {
                    begin(Using.ABILITY);
                    abilityHold = ab.holdTicks() > 0 ? ab.holdTicks() : p.getMainHandItem().getUseDuration(p);
                }
            } else {
                abilityUsed.put(i, tick);
                aim(p, ab.aim());
                if (!a.pressKey(ab.key(), Math.max(1, ab.holdTicks()))) {
                    notes.add("key " + ab.key() + " cannot be pressed by this actor");
                    abilityUsed.put(i, Integer.MAX_VALUE / 2);
                    continue;
                }
                used.add(ab.key());
            }
            return true;
        }
        return false;
    }

    private void aim(Player p, String how) {
        Vec3 eye = p.getEyePosition();
        switch (how) {
            case "up" -> a.setRotation(p.getYRot(), -90);
            case "down" -> a.setRotation(p.getYRot(), 90);
            case "away" -> {
                if (target != null) a.lookAt(eye.add(eye.subtract(target.getEyePosition()).multiply(1, 0, 1)));
            }
            default -> {
                if (target != null) a.lookAt(target.getBoundingBox().getCenter());
            }
        }
    }

    // ---- feet -----------------------------------------------------------------------------------------------------

    /** Keeps off other enemies within {@code r} blocks. */
    private double crowd(Player p, Vec3 d, double r, double weight) {
        double v = 0;
        for (Entity e : threats) {
            if (e == target || Threats.shoots(e)) continue;
            double dist = e.distanceTo(p);
            if (dist < r) v += weight * away(p, e.position(), d) * (1 - dist / r);
        }
        return v;
    }

    private void backOff(Player p, double weight) {
        Entity e = target != null ? target : threats.isEmpty() ? null : threats.get(0);
        if (e == null) {
            a.stopMoving();
            return;
        }
        Vec3 from = e.position();
        Steering.walk(a, Steering.choose(p, d -> weight * away(p, from, d) + crowd(p, d, 5, 0.6), 0.05), e.getEyePosition(), false);
    }

    /** Moves so that the target's distance (feet to feet) is between min and max, circling when it is. */
    private void space(Player p, Entity e, double min, double max, boolean strafe, boolean jump) {
        double dist = horizontal(p, e);
        if (tick - lastTurn > 50 + (tick % 23)) {
            circle = -circle;
            lastTurn = tick;
        }
        Vec3 to = e.position();
        Vec3 side = new Vec3(-(to.z - p.getZ()), 0, to.x - p.getX());
        double len = Math.max(1e-3, side.length());
        Steering.Step s = Steering.choose(p, d -> {
            double away = away(p, to, d), v = crowd(p, d, 4, 0.5);
            if (dist > max) v -= away * 1.2;
            else if (dist < min) v += away * 1.2;
            else if (strafe) v += circle * (d.x * side.x + d.z * side.z) / len * 0.6;
            else if (d == Vec3.ZERO) v += 0.2;
            double lead = p.position().add(d).distanceTo(anchor);
            return lead > order.leash ? v - (lead - order.leash) : v;
        }, 0.02);
        if (s.still() && strafe && dist >= min && dist <= max) circle = -circle;
        Steering.walk(a, s, aimPoint(p, e), jump);
    }

    private static double horizontal(Player p, Entity e) {
        return Math.hypot(e.getX() - p.getX(), e.getZ() - p.getZ());
    }

    private static Vec3 aimPoint(Player p, Entity e) {
        AABB b = e.getBoundingBox();
        double y = Math.clamp(p.getEyeY(), b.minY + b.getYsize() * 0.3, b.minY + b.getYsize() * 0.9);
        return new Vec3(b.getCenter().x, y, b.getCenter().z);
    }

    /** Walks to the target along a path. False when there is none. */
    private boolean chase(Player p, Entity e, double range) {
        if (chase == null || tick - chaseSince > 20) {
            chase = MoveTask.near(a, e.blockPosition(), Math.max(1.5, range), true, 4_000).chase();
            chaseSince = tick;
        }
        try {
            if (chase.tick(tick) != null) chase = null;
            return true;
        } catch (RpcException ex) {
            chase = null;
            a.stopMoving();
            if (++chaseFails >= 5) {
                chaseFails = 0;
                skipUntil.put(e.getId(), tick + 200);
            }
            return false;
        }
    }

    // ---- weapons --------------------------------------------------------------------------------------------------

    private List<Weapons.Weapon> arsenal = List.of();
    private int arsenalAt = -100;
    private @Nullable Entity arsenalFor;

    private Weapons.@Nullable Weapon best(Player p, boolean melee) {
        if (tick - arsenalAt > 20 || arsenalFor != target) {
            String named = tactic.rangedWeapon() != null ? tactic.rangedWeapon() : tactic.weapon();
            arsenal = Weapons.all(p, target, order.weaponProfile, named == null ? null : Lookup.items(List.of(named)));
            arsenalAt = tick;
            arsenalFor = target;
        }
        String type = target == null ? "" : Threats.type(target);
        for (String spec : new String[] {melee ? tactic.weapon() : tactic.rangedWeapon(), tactic.weapon()}) {
            if (spec == null) continue;
            if (spec.equals("hand")) {
                if (melee) return arsenal.get(arsenal.size() - 1).slot() < 0 ? arsenal.get(arsenal.size() - 1) : null;
                continue;
            }
            var match = Lookup.items(List.of(spec));
            Weapons.Weapon unloaded = null;
            for (Weapons.Weapon w : arsenal) {
                if (w.melee() != melee || w.slot() < 0 || !match.test(p.getInventory().getItem(w.slot()))) continue;
                if (w.loaded()) return w;
                unloaded = w;
            }
            if (unloaded != null) return null;
            // A weapon named for melee that has no attack damage of its own: hit with it anyway.
            if (melee && tactic.style() == Tactic.Style.MELEE && tactic.weapon() != null) {
                int slot = Inv.find(p, match);
                if (slot >= 0) return new Weapons.Weapon(slot, Ser.id(p.getInventory().getItem(slot)), Weapons.Use.MELEE, 1, 2, 0, 0, 3, true, null);
            }
        }
        if (melee && target instanceof LivingEntity le && le.isBlocking()) {
            // An axe knocks a shield down for five seconds; anything else only wears it.
            for (Weapons.Weapon w : arsenal) {
                if (w.melee() && w.slot() >= 0 && p.getInventory().getItem(w.slot()).canDisableShield(le.getUseItem(), le, p)) return w;
            }
        }
        Weapons.Weapon first = null;
        for (Weapons.Weapon w : arsenal) {
            if (w.melee() != melee || !w.loaded()) continue;
            if (first == null) first = w;
            if (!useless.contains(w.id() + ">" + type)) return w;
        }
        return melee ? first : null;
    }

    /** Whether to shoot now rather than hit. */
    private boolean useRanged(Player p) {
        if (target == null) return false;
        Weapons.Weapon w = best(p, false);
        if (w == null || tactic.style() == Tactic.Style.MELEE) {
            if (shooting) letGo();
            return shooting = false;
        }
        double d = target.distanceTo(p);
        boolean yes;
        if (!(target instanceof LivingEntity)) yes = true; // end crystals explode
        else if (tactic.style() == Tactic.Style.RANGED) yes = d > 2.5 || kiting;
        else {
            boolean goodBlade = best(p, true) instanceof Weapons.Weapon m && m.damage() >= 4;
            // Something as fast as a sprinting player leaves no time to shoot: take its blows on the shield instead.
            double near = goodBlade ? kites > 1 && canParry(p, target) ? 12 : 5 : 2.5;
            // Once shooting, go on until it is really close; once hitting, do not change for a step of knockback.
            yes = d > (shooting ? near : near + 3) || target.getY() - p.getY() > 3.5 || skipUntil.getOrDefault(target.getId(), 0) > tick;
        }
        if (!yes && shooting) letGo();
        return shooting = yes;
    }

    private void melee(Player p) {
        Entity e = target;
        Weapons.Weapon w = best(p, true);
        if (w == null || e == null) return;
        Entity part = Threats.part(p, e);
        Vec3 eye = p.getEyePosition();
        boolean held = using == Using.SHIELD || hold(p, w);
        boolean reach = p.canInteractWithEntity(part, -0.15) && Threats.clear(p, eye, Threats.nearest(part.getBoundingBox(), eye));
        float charge = p.getAttackStrengthScale(0.5f);
        int left = (int) Math.ceil((1 - charge) * p.getCurrentItemAttackStrengthDelay());
        boolean ready = held && charge >= 0.95f && tick - lastHit >= 10;

        // A sword's sweep on the ground would also hit a player, pet or villager beside the target; a hit from a jump does not.
        boolean bystander = held && p.getMainHandItem().canPerformAction(net.neoforged.neoforge.common.ItemAbilities.SWORD_SWEEP)
                && !a.level().getEntities(p, e.getBoundingBox().inflate(1.2, 0.5, 1.2), x -> x != e && x instanceof LivingEntity && x.isAlive()
                        && (x instanceof Player || Threats.owned(x) || x instanceof net.minecraft.world.entity.npc.Npc) && !Threats.hostile(p, x) && !wanted(p, x)).isEmpty();
        boolean parry = canParry(p, e);
        boolean cover = parry && horizontal(p, e) < reachOf(p, e) + 0.8 && awaitBlow(e);
        if (cover && held) raise(p, e.getEyePosition(), tick + 2);
        if (reach && ready && !cover) {
            boolean rising = tick - jumpedAt < 12 && !p.onGround() && (p.getDeltaMovement().y > 0 || p.fallDistance <= 0);
            if (!rising && !(bystander && p.onGround() && headroom(p) && !p.isInWater())) {
                if (using == Using.SHIELD) letGo();
                a.lookAt(part.getBoundingBox().getCenter());
                if (!p.onGround() && p.fallDistance > 0 && !p.isSprinting()) crits++;
                float before = e instanceof LivingEntity le ? le.getHealth() : 0;
                a.attack(part);
                lastHit = tick;
                hits++;
                used.add(w.id());
                if (e instanceof LivingEntity le && le.getHealth() >= before && !le.isBlocking()) inVain(w);
            }
        }
        // A raised shield slows the feet to a crawl, so it only pays once a foe is about to be in its own reach.
        boolean closeFoe = false;
        for (Entity t : threats) closeFoe |= !Threats.shoots(t) && horizontal(p, t) < reachOf(p, t) + 0.5;
        boolean stepOut = tactic.style() == Tactic.Style.HIT_AND_RUN && !parry;
        // Between two hits the shield is free protection, as long as it is down again in time.
        if (held && !stepOut && !parry && closeFoe && left >= 7 && tick - jumpedAt > 12) raise(p, e.getEyePosition(), tick + left - 1);

        boolean crowdNear = threats.stream().filter(t -> t.distanceTo(p) < 3.5).count() > 1;
        boolean jump = (tactic.crits() && !crowdNear && !parry || bystander) && reach && held && !stepOut && using == Using.NOTHING && p.onGround() && !p.isInWater()
                && left <= 6 && tick - jumpedAt > 14 && !p.isSprinting() && headroom(p);
        if (jump) jumpedAt = tick;

        double size = (e.getBbWidth() + p.getBbWidth()) / 2, arm = p.entityInteractionRange();
        boolean direct = Threats.sees(p, e) && Math.abs(e.getY() - p.getY()) < 1.6 && horizontal(p, e) < 7;
        if (!direct && !reach) {
            if (using == Using.SHIELD) letGo();
            if (!chase(p, e, 1.5)) space(p, e, 0, 1, false, false);
            return;
        }
        chase = null;
        if (stepOut && left > 3) space(p, e, arm + size + 1.2, arm + size + 3, tactic.strafe(), false);
        else {
            // A player's arm is longer than a mob's: stay where only the player hits.
            double max = arm + size - 0.45, min = Math.min(max - 0.5, reachOf(p, e) + 0.6);
            space(p, e, stepOut ? size + 0.5 : min, max, tactic.strafe() && using == Using.NOTHING, jump);
        }
    }

    /**
     * Whether to fight one strong mob around its own rhythm. After a blow a mob needs a second for the next one: the shield
     * takes the blow, and that second is good for two hits. Weak mobs die faster from plain hitting, and in a crowd somebody
     * always strikes.
     */
    private boolean canParry(Player p, Entity e) {
        if (!tactic.shield() || !(e instanceof Mob) || Threats.shoots(e) || Threats.blastRadius(e) > 0) return false;
        if (Threats.attackDamage(e) < 6 && !Threats.boss(e) && !Threats.elite(e)) return false;
        for (Entity t : threats) if (t != e && !Threats.shoots(t) && horizontal(p, t) < reachOf(p, t) + 1.5) return false;
        ItemStack shield = Supplies.shield(a, true);
        return shield != null && !p.getCooldowns().isOnCooldown(shield.getItem());
    }

    /** Whether the mob's next blow may come any moment. One that does not strike within two seconds is hit anyway. */
    private boolean awaitBlow(Entity e) {
        if (tick - track(e).struck <= 14) {
            parrySince = -1;
            return false;
        }
        if (parrySince < 0 || tick - parrySince > 60) parrySince = tick;
        return tick - parrySince < 40;
    }

    /** Distance between the feet from which a mob's or player's blow lands. */
    private static double reachOf(Player p, Entity e) {
        double boxes = (e.getBbWidth() + p.getBbWidth()) / 2;
        return e instanceof Player other ? boxes + other.entityInteractionRange() : Math.max(boxes + 0.83, REACH.getOrDefault(Threats.type(e), 0.0));
    }

    private static boolean headroom(Player p) {
        return p.level().noCollision(p, p.getBoundingBox().expandTowards(0, 1.1, 0));
    }

    /** On the client a hit's effect shows only after the server answered: several hits without any are needed to judge. */
    private void inVain(Weapons.Weapon w) {
        if (++inVain < (w.melee() ? 8 : 10) || target == null) return;
        useless.add(w.id() + ">" + Threats.type(target));
        inVain = 0;
    }

    private void ranged(Player p) {
        Entity e = target;
        Weapons.Weapon w = best(p, false);
        if (w == null || e == null) return;
        double d = e.distanceTo(p);
        double min = tactic.minDistance(), max = Math.min(tactic.maxDistance(), w.range());
        boolean held = hold(p, w);
        boolean sees = Threats.sees(p, e);

        // Run first when something that has to come close is close; shoot again from a few blocks further.
        boolean hunted = nearestMelee(p) < min && !(nearestMelee(p) > 5 && using == Using.DRAW);
        if (!kiting && hunted && tick - kiteSince > 40) {
            kiting = true;
            kites++;
            kiteSince = tick;
        }
        if (kiting && (nearestMelee(p) > min + 3 || tick - kiteSince > 60)) kiting = false;
        if (kiting) {
            if (using != Using.NOTHING) letGo();
            if (!fightBack(p)) run(p);
            return;
        }
        if (!sees || d > max) {
            if (using == Using.HOLD) letGo();
            if (!chase(p, e, Math.max(2, Math.min(max, d) - 3))) space(p, e, min, max, tactic.strafe(), false);
            if (using != Using.DRAW) return;
        } else {
            chase = null;
        }

        Track t = track(e);
        Vec3 own = new Vec3(p.getX() - p.xOld, p.onGround() ? 0 : p.getY() - p.yOld, p.getZ() - p.zOld);
        Vec3 at = e.getBoundingBox().getCenter();
        Ballistics.Shot shot = Weapons.shot(w);
        Ballistics.Aim aim = Ballistics.solve(p.getEyePosition(), at, t.velocity().subtract(own), shot);
        if (sees && d <= max) space(p, e, min, max, tactic.strafe(), false);
        if (aim == null) return;
        a.setRotation(aim.yaw(), aim.pitch());
        if (!held || !sees || friendInLine(p, at)) {
            if (using == Using.HOLD) letGo();
            return;
        }
        switch (w.use()) {
            case DRAW -> {
                if (using != Using.DRAW) start(p, Using.DRAW, w);
                else if (!p.isUsingItem()) using = Using.NOTHING;
                else if (p.getTicksUsingItem() >= w.drawTicks()) {
                    a.holdUse(false);
                    using = Using.NOTHING;
                    fired(p, w);
                }
            }
            case CROSSBOW -> {
                if (CrossbowItem.isCharged(p.getMainHandItem())) {
                    if (using == Using.DRAW) {
                        a.holdUse(false);
                        using = Using.NOTHING;
                        return;
                    }
                    if (tick - lastShot < 5) return;
                    a.useItem(InteractionHand.MAIN_HAND);
                    fired(p, w);
                } else if (using != Using.DRAW) start(p, Using.DRAW, w);
                else if (p.getTicksUsingItem() >= w.drawTicks()) {
                    a.holdUse(false);
                    using = Using.NOTHING;
                } else if (!p.isUsingItem()) using = Using.NOTHING;
            }
            case CLICK -> {
                if (tick - lastRangedUse < Math.max(2, w.cooldownTicks()) || p.getCooldowns().isOnCooldown(p.getMainHandItem().getItem())) return;
                lastRangedUse = tick;
                a.useItem(InteractionHand.MAIN_HAND);
                // A wand that is "used" for a moment (casting) is held until the item itself ends it.
                if (p.isUsingItem()) begin(Using.HOLD);
                fired(p, w);
            }
            case HOLD -> {
                if (using != Using.HOLD) start(p, Using.HOLD, w);
                else if (!p.isUsingItem()) using = Using.NOTHING;
                if (using == Using.HOLD && (tick - usingSince) % 20 == 0) fired(p, w);
            }
            case KEY -> {
                if (tick - lastRangedUse < Math.max(2, w.cooldownTicks()) || w.profile() == null) return;
                lastRangedUse = tick;
                if (!a.pressKey(w.profile().key(), Math.max(1, w.profile().drawTicks()))) {
                    useless.add(w.id() + ">" + t.type);
                    notes.add("key " + w.profile().key() + " cannot be pressed by this actor");
                    return;
                }
                fired(p, w);
            }
            default -> { }
        }
    }

    private void start(Player p, Using u, Weapons.Weapon w) {
        if (tick - lastRangedUse < 4) return;
        lastRangedUse = tick;
        letGo();
        a.useItem(InteractionHand.MAIN_HAND);
        if (p.isUsingItem()) begin(u);
        else inVain(w); // out of ammunition, energy or mana
    }

    // ---- learning how a weapon shoots ----

    private @Nullable Set<Integer> beforeShot;
    private Weapons.@Nullable Weapon lastWeapon;
    private @Nullable Entity watched;
    private Vec3 watchedVelocity = Vec3.ZERO;

    private void fired(Player p, Weapons.Weapon w) {
        shots++;
        lastShot = tick;
        lastWeapon = w;
        used.add(w.id());
        arsenalAt = -100; // count the ammunition again
        inVain(w);
        watched = null;
        beforeShot = null;
        Weapons.Learned l = Weapons.learned(w.id());
        if (l.shot == null && l.blindShots < 3) {
            // On a server the projectile exists already; those of earlier shots are older than a tick.
            beforeShot = new HashSet<>();
            for (Entity e : near(p)) if (e.tickCount > 1) beforeShot.add(e.getId());
        }
    }

    private List<Entity> near(Player p) {
        return a.level().getEntities(p, p.getBoundingBox().inflate(8), e -> !(e instanceof LivingEntity) && !(e instanceof net.minecraft.world.entity.item.ItemEntity)
                && !(e instanceof net.minecraft.world.entity.ExperienceOrb));
    }

    /** Measures the first projectile of an unknown weapon: its speed, drop and drag decide how the next shots are aimed. */
    private void watchShots(Player p) {
        if (lastWeapon == null || beforeShot == null) return;
        Weapons.Learned l = Weapons.learned(lastWeapon.id());
        if (watched == null) {
            Vec3 look = p.getViewVector(1f);
            for (Entity e : near(p)) {
                Vec3 v = e.getDeltaMovement();
                if (beforeShot.contains(e.getId()) || v.length() < 0.2 || v.normalize().dot(look) < 0.7) continue;
                watched = e;
                watchedVelocity = v;
                return;
            }
            // The server's answer takes its time on a client.
            if (tick - lastShot > 6 + a.serverAnswerTicks()) {
                l.blindShots++;
                beforeShot = null;
            }
            return;
        }
        Vec3 v = watched.getDeltaMovement();
        double h0 = Math.hypot(watchedVelocity.x, watchedVelocity.z), h1 = Math.hypot(v.x, v.z);
        beforeShot = null;
        if (!watched.isAlive() || h0 < 0.1 || h1 < 0.05) return;
        double drag = Math.clamp(h1 / h0, 0.8, 1.0), gravity = Math.clamp(watchedVelocity.y * drag - v.y, 0.0, 0.3);
        l.shot = new Ballistics.Shot(watchedVelocity.length() / Math.pow(drag, Math.max(0, watched.tickCount - 2)), gravity < 0.004 ? 0 : gravity, drag);
    }

    /** Players, pets, villagers and other peaceful creatures are not shot through. */
    private boolean friendInLine(Player p, Vec3 to) {
        Vec3 eye = p.getEyePosition();
        for (Entity e : a.level().getEntities(p, new AABB(eye, to).inflate(1), x -> x instanceof LivingEntity && x.isAlive() && x != target)) {
            if (Threats.hostile(p, e) || wanted(p, e)) continue;
            if (e.getBoundingBox().inflate(0.4).clip(eye, to).isPresent()) return true;
        }
        return false;
    }

    // ---- holding off ----------------------------------------------------------------------------------------------

    private int apartSince = -1;

    /** Shield towards the attacker and away from it; done once it has kept its distance for a while. */
    private @Nullable Object defend(Player p) {
        Entity e = target;
        if (e == null) return null;
        if (shooting) {
            letGo();
            shooting = false;
        }
        chase = null;
        double d = e.distanceTo(p);
        boolean dangerous = d < 5 || e instanceof LivingEntity le && le.isUsingItem() && Threats.sees(p, e);
        if (dangerous && raise(p, e.getEyePosition(), tick + 8)) {
            apartSince = -1;
            backOff(p, 1);
            return null;
        }
        if (using == Using.SHIELD) return null; // lowered by projectiles() when its time is up
        if (d >= order.fleeDistance) {
            if (apartSince < 0) apartSince = tick;
            a.lookAt(e.getEyePosition());
            a.stopMoving();
            return tick - apartSince > 60 ? end("safe") : null;
        }
        apartSince = -1;
        run(p);
        return null;
    }

    // ---- retreat --------------------------------------------------------------------------------------------------

    /** While running: hits what is in reach anyway, for the knockback. */
    private boolean fightBack(Player p) {
        if (using != Using.NOTHING || tick - lastHit < 10 || p.getAttackStrengthScale(0.5f) < 0.95f) return false;
        for (Entity e : threats) {
            if (Threats.swelling(e) > 0 || e.distanceTo(p) > 3 || !p.canInteractWithEntity(e, -0.15) || !Threats.sees(p, e)) continue;
            a.lookAt(e.getBoundingBox().getCenter());
            a.attack(e);
            lastHit = tick;
            hits++;
            return true;
        }
        return false;
    }

    private void run(Player p) {
        Steering.Step s = Steering.choose(p, d -> {
            double v = 0;
            for (Entity e : threats) {
                double dist = Math.max(1, e.distanceTo(p));
                if (dist < order.fleeDistance + 4) v += away(p, e.position(), d) * 4 / dist;
            }
            return Math.max(-1.5, Math.min(1.5, v));
        }, 0.25);
        Steering.walk(a, s, s.still() && !threats.isEmpty() ? threats.get(0).getEyePosition() : null, false);
    }

    private @Nullable Object retreat(Player p) {
        chase = null;
        double h = p.getHealth() / p.getMaxHealth(), nearest = 99;
        for (Entity e : threats) if (Threats.engaged(p, e) || e.distanceTo(p) < 6 || Threats.sees(p, e)) nearest = Math.min(nearest, e.distanceTo(p));
        if (h < 0.3 && tick % 10 == 0 && using == Using.NOTHING) Supplies.totem(a);
        if (using == Using.EAT && eating(p)) {
            if (nearest < order.fleeDistance && !threats.isEmpty()) backOff(p, 1);
            else a.stopMoving();
            return null;
        }
        if (using == Using.EAT) letGo();

        boolean safe = nearest >= order.fleeDistance;
        double enough = order.flee ? 0.9 : Math.max(tactic.healBelow(), Math.min(0.9, tactic.retreatBelow() + 0.35));
        if (h < enough && tick - lastHeal > 40) {
            int slot = nearest > 5 || urgent(p) || h < 0.2 && nearest > 2.5 ? Supplies.quickHeal(p) : -1;
            if (slot < 0 && nearest > 10 && p.getFoodData().needsFood()) slot = Supplies.food(p);
            if (slot >= 0 && consume(p, slot)) return null;
        }
        if (!order.flee && h >= enough) {
            retreating = false;
            lastProgress = tick;
            return null;
        }
        if (safe) {
            a.stopMoving();
            if (p.isInWater()) a.move(0, 0, true, false, false);
            if (safeSince < 0) safeSince = tick;
            if (order.flee && (h >= enough || tick - safeSince > 40 && !recovering(p))) return end("safe");
            if (!order.flee && tick - safeSince > 60 && !recovering(p)) return end("retreated");
        } else {
            if (nearest < 99) safeSince = -1;
            Threats.Incoming in = Threats.incoming(p, 10);
            if (in != null && raise(p, in.projectile().position(), tick + (int) in.ticks() + 2)) {
                a.lookAt(in.projectile().position());
                a.stopMoving();
                return null;
            }
            if (using == Using.SHIELD && tick < shieldUntil) return null;
            letGo();
            if (!(nearest < 3 && fightBack(p))) run(p);
        }
        if (tick - retreatSince > 20 * 30) return end(safe ? "retreated" : "could_not_escape");
        return null;
    }

    /** Whether waiting makes the player healthier: natural regeneration needs a full stomach. */
    private boolean recovering(Player p) {
        if (p.getHealth() > retreatHealth + 0.4f) {
            retreatHealth = p.getHealth();
            safeSince = tick;
            return true;
        }
        return p.getFoodData().getFoodLevel() >= 18 && tick - safeSince < 120;
    }

    // ---- the end --------------------------------------------------------------------------------------------------

    private Object end(String why) {
        outcome = why;
        return report();
    }

    public JsonObject report() {
        Player p = a.player();
        JsonObject o = new JsonObject();
        o.addProperty("outcome", outcome == null ? retreating ? "retreating" : "fighting" : outcome);
        o.addProperty("seconds", seconds());
        o.addProperty("health", Ser.round(p.getHealth()) + "/" + Ser.round(p.getMaxHealth()));
        if (p.getFoodData().getFoodLevel() < 18) o.addProperty("food", p.getFoodData().getFoodLevel());
        JsonObject k = new JsonObject();
        kills.forEach(k::addProperty);
        o.add("kills", k);
        o.addProperty("damage_dealt", Ser.round(dealt));
        o.addProperty("damage_taken", Ser.round(taken));
        if (!takenFrom.isEmpty()) {
            JsonObject by = new JsonObject();
            takenFrom.forEach((s, v) -> by.add(s, Json.obj("damage", Ser.round(v[0]), "hits", (int) v[1])));
            o.add("taken_from", by);
        }
        if (hits > 0) o.addProperty("hits", hits);
        if (crits > 0) o.addProperty("crits", crits);
        if (shots > 0) {
            o.addProperty("shots", shots);
            o.addProperty("shots_hit", Math.min(shots, shotsHit));
        }
        if (blocks > 0) o.addProperty("shield_raised", blocks);
        if (healed > 0) o.addProperty("healed_times", healed);
        if (retreats > 0 && !order.flee) o.addProperty("retreats", retreats);
        if (!used.isEmpty()) o.add("used", Json.strings(used));
        if (!presetId.isEmpty()) o.addProperty("tactic", presetId);
        if (target != null && target.isAlive()) {
            JsonObject t = Threats.describe(p, target);
            Map<String, String> sig = Threats.signals(target);
            if (!sig.isEmpty()) t.add("target_data", data(sig));
            o.add("target", t);
        }
        long around = threats.stream().filter(e -> e != target && e.isAlive()).count();
        if (around > 0) o.addProperty("other_threats", around);
        // What to learn from: only worth its tokens when the fight is not a plain win.
        boolean tough = taken > p.getMaxHealth() * 0.3 || (target != null && target.isAlive() && (Threats.boss(target) || Threats.elite(target)));
        if (tough && !hurtLog.isEmpty()) o.add("hurt_log", Json.arr(hurtLog));
        if (tough && !signalLog.isEmpty()) o.add("target_changes", Json.arr(signalLog));
        if (!notes.isEmpty()) o.add("notes", Json.strings(new LinkedHashSet<>(notes)));
        String advice = advice();
        if (advice != null) o.addProperty("next", advice);
        return o;
    }

    private @Nullable String advice() {
        if (outcome == null) return "still going by itself: combat_status waits for more, combat_adjust changes the tactic, action_stop ends it";
        return switch (outcome) {
            case "died" -> "see taken_from and hurt_log for what did it; respawn, then bring better gear or another tactic";
            case "retreated", "could_not_escape" -> "heal (food above 17 regenerates) and improve gear or tactic before another try";
            case "no_damage" -> "the target may be immune to these weapons or in an invulnerable phase: knowledge_search its name, try another weapon";
            case "unreachable" -> "use a ranged weapon, or get to a spot with a way to it first";
            case "time_up" -> "call combat_fight again to go on, with another tactic if the target's health hardly moved";
            default -> null;
        };
    }

    @Override
    public void onStop() {
        letGo();
        if (chase != null) chase.onStop();
        a.holdUse(false);
        a.stopMoving();
    }
}

package dev.allay.combat;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.ChatInbox;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.actor.tasks.MoveTask;
import dev.allay.bridge.RpcException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/** The combat side of one actor: its guard (the reflex that defends it between an agent's calls) and its last fight. */
public final class Combat implements TaskRunner.Reflex {
    /** What the agent asked the guard to do. */
    public record Guard(double radius, JsonObject tactic, String players, boolean interrupt) {}

    private static final Map<String, Combat> ALL = new ConcurrentHashMap<>();

    private final Actor a;
    private @Nullable Guard guard;
    @Nullable JsonObject lastReport;
    /** Entities the guard could not do anything about, until a game time. */
    private final Map<Integer, Long> leaveAlone = new HashMap<>();

    private Combat(Actor a) {
        this.a = a;
    }

    /** Called on the actor's game thread. */
    public static Combat of(Actor a) {
        UUID id = a.player().getUUID();
        Combat c = ALL.compute((a.isClientSide() ? "c" : "s") + id, (k, old) -> old != null && old.a == a ? old : new Combat(a));
        a.tasks().setReflex(c);
        return c;
    }

    public @Nullable Guard guard() {
        return guard;
    }

    public void setGuard(@Nullable Guard g) {
        guard = g;
        leaveAlone.clear();
    }

    /** Players the user trusts (the list for chat) are not struck back at by the guard: it was most likely an accident. */
    static boolean trusted(Actor a, Player other) {
        ChatInbox inbox = a.inbox();
        return inbox != null && inbox.trust(other.getGameProfile().getName()).equals("trusted");
    }

    /** The result of the actor's last fight, or null. */
    public static @Nullable JsonObject lastReport(Actor a) {
        return of(a).lastReport;
    }

    /** The running fight, whether asked for or begun by the guard. */
    static @Nullable FightTask running(Actor a) {
        if (a.tasks().reflexTask() instanceof Defence d && d.fight != null) return d.fight;
        return a.tasks().current() instanceof FightTask f ? f : null;
    }

    @Override
    public void everyTick() {
        Player p = a.player();
        if (p.isDeadOrDying()) Aggressors.forget(p);
        else Aggressors.watch(p);
    }

    @Override
    public TaskRunner.@Nullable Task engage(TaskRunner.@Nullable Task current) {
        Guard g = guard;
        Player p = a.player();
        if (g == null || p.isDeadOrDying() || p.isCreative() || p.isSpectator() || p.isSleeping() || !a.canMove() || a.personSteering()) return null;
        if (current != null && !g.interrupt()) return null;
        long now = p.level().getGameTime();
        Entity danger = null;
        for (Entity e : Threats.hostiles(p, Math.max(g.radius(), 24))) {
            if (leaveAlone.getOrDefault(e.getId(), 0L) > now) continue;
            if (e instanceof Player other) {
                if (g.players().equals("ignore") || trusted(a, other)) continue;
                danger = e;
                break;
            }
            boolean hitMe = Threats.lastAttacker(p) == e;
            // Something merely standing around behind a wall is no reason to drop the work.
            if (hitMe || (e.distanceTo(p) <= g.radius() && Threats.engaged(p, e) && Threats.sees(p, e))) {
                danger = e;
                break;
            }
        }
        if (danger == null) return null;
        FightTask.Order o = new FightTask.Order();
        o.radius = Math.max(8, g.radius() + 2);
        o.leash = 16;
        o.maxTicks = 20 * 40;
        o.tactic = g.tactic();
        o.players = g.players();
        o.byGuard = true;
        return new Defence(o, danger, current != null);
    }

    /** A fight the guard began, and the way back to the work it interrupted. */
    private final class Defence implements TaskRunner.Task {
        private final FightTask.Order order;
        private final Entity cause;
        private final boolean goBack;
        private final BlockPos from = a.player().blockPosition();
        private final ItemStack held = a.player().getMainHandItem().copy();
        private @Nullable FightTask fight;
        private @Nullable JsonObject report;
        private @Nullable MoveTask back;
        private int since;

        Defence(FightTask.Order order, Entity cause, boolean goBack) {
            this.order = order;
            this.cause = cause;
            this.goBack = goBack;
        }

        @Override
        public String name() {
            return "guard";
        }

        @Override
        public String progress() {
            return fight == null ? "returning to work" : fight.progress();
        }

        @Override
        public boolean guardsItself() {
            return true;
        }

        @Override
        public @Nullable Object tick(int tick) {
            if (report == null) {
                if (fight == null) {
                    Player p = a.player();
                    if (p.containerMenu != p.inventoryMenu) a.closeMenu();
                    fight = new FightTask(a, order);
                    since = tick - 1;
                }
                Object r;
                try {
                    r = fight.tick(tick - since);
                } catch (RpcException e) {
                    r = fight.report();
                }
                if (r == null) return null;
                report = (JsonObject) r;
                report.remove("next");
                report.addProperty("cause", cause instanceof Player pl ? "player " + pl.getGameProfile().getName() : Threats.type(cause));
                String outcome = report.get("outcome").getAsString();
                if (outcome.equals("no_damage") || outcome.equals("unreachable") || outcome.equals("time_up")) {
                    leaveAlone.put(cause.getId(), a.level().getGameTime() + 20 * 30);
                }
                fight.onStop();
                fight.finished(null);
                lastReport = report;
                fight = null;
                if (!goBack || a.player().isDeadOrDying()) return report;
                restoreHand();
                since = tick;
                back = a.player().blockPosition().distSqr(from) > 2 ? MoveTask.near(a, from, 1, true, 4_000) : null;
            }
            if (back == null || tick - since > 200) return report;
            try {
                return back.tick(tick - since) == null ? null : report;
            } catch (RpcException e) {
                report.addProperty("note", "could not get back to " + from.toShortString() + ", where the work was interrupted");
                return report;
            }
        }

        /** The interrupted work goes on with what it had in hand. */
        private void restoreHand() {
            if (held.isEmpty()) return;
            int slot = Inv.find(a.player(), s -> ItemStack.isSameItem(s, held));
            if (slot >= 0) Inv.toHand(a, slot);
        }

        @Override
        public void onStop() {
            if (fight != null) {
                fight.onStop();
                fight.finished(null);
            }
            if (back != null) back.onStop();
            a.stopMoving();
        }
    }

    JsonObject describeGuard() {
        JsonObject o = new JsonObject();
        o.addProperty("on", guard != null);
        if (guard != null) {
            o.addProperty("radius", guard.radius());
            o.addProperty("players", guard.players());
            o.addProperty("interrupt_work", guard.interrupt());
            if (guard.tactic().size() > 0) o.add("tactic", guard.tactic());
        }
        return o;
    }

}

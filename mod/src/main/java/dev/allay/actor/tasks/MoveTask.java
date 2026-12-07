package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.PathFinder;
import dev.allay.actor.TaskRunner;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Walks the actor along an A* path to any position satisfying {@code goal}; repaths when stuck. */
public final class MoveTask implements TaskRunner.Task {
    private final Actor a;
    private Predicate<BlockPos> goal;
    /** Used when no spot satisfies {@link #goal}: the strict goal is tried first. */
    private @Nullable Predicate<BlockPos> fallbackGoal;
    private final BlockPos target;
    private final boolean sprint;
    private final int maxNodes;
    private @Nullable List<BlockPos> path;
    private boolean complete;
    private int idx;
    private int repaths;
    private int lastProgress;
    private int ticks;
    private double bestDist = Double.MAX_VALUE;
    private double lastPartialEnd = Double.MAX_VALUE;
    private @Nullable String screenAtStart;

    public MoveTask(Actor a, Predicate<BlockPos> goal, BlockPos target, boolean sprint) {
        this(a, goal, target, sprint, 40_000);
    }

    public MoveTask(Actor a, Predicate<BlockPos> goal, BlockPos target, boolean sprint, int maxNodes) {
        this.a = a;
        this.goal = goal;
        this.target = target;
        this.sprint = sprint;
        this.maxNodes = maxNodes;
        if (!a.canMove()) throw RpcException.unavailable("this actor cannot be moved from here");
    }

    /** Goal: feet within {@code range} blocks of {@code target}. */
    public static MoveTask near(Actor a, BlockPos target, double range, boolean sprint) {
        return near(a, target, range, sprint, 40_000);
    }

    public static MoveTask near(Actor a, BlockPos target, double range, boolean sprint, int maxNodes) {
        BlockPos t = feetTarget(a, target);
        double r2 = range * range;
        return new MoveTask(a, p -> p.distSqr(t) <= r2 + 1e-6, t, sprint, maxNodes);
    }

    /** Agents often give the block they want to stand ON: move such targets up to the free space above. */
    static BlockPos feetTarget(Actor a, BlockPos target) {
        BlockPos t = target;
        for (int i = 0; i < 2 && PathFinder.solidAt(a.level(), t) && !PathFinder.standableAt(a.level(), t); i++) t = t.above();
        if (PathFinder.standableAt(a.level(), t)) return t;
        // A point in the air (the top of a portal, a machine's upper half): stand on the ground below it instead.
        if (!PathFinder.solidAt(a.level(), target)) {
            for (BlockPos d = target.below(); d.getY() >= target.getY() - 16 && !PathFinder.solidAt(a.level(), d); d = d.below()) {
                if (PathFinder.standableAt(a.level(), d)) return d;
            }
        }
        return target;
    }

    /** Like {@link #reach}, but at least two blocks away sideways so the body cannot overlap the target block. */
    public static MoveTask reachClear(Actor a, BlockPos target) {
        double reach = Math.max(2.5, a.player().blockInteractionRange() - 0.8);
        double r2 = reach * reach;
        Vec3 c = Vec3.atCenterOf(target);
        return new MoveTask(a, p -> (Math.max(Math.abs(p.getX() - target.getX()), Math.abs(p.getZ() - target.getZ())) >= 2
                        || p.getY() > target.getY() || p.getY() + 1 < target.getY())
                && new Vec3(p.getX() + 0.5, p.getY() + 1.62, p.getZ() + 0.5).distanceToSqr(c) <= r2, target, false);
    }

    private static boolean wet(Actor a, BlockPos p) {
        return a.level().getFluidState(p).is(net.minecraft.tags.FluidTags.WATER);
    }

    /** Goal: a spot from which the block at {@code target} is within interaction reach (and not inside it). */
    public static MoveTask reach(Actor a, BlockPos target) {
        double reach = Math.max(2.5, a.player().blockInteractionRange() - 0.8);
        double r2 = reach * reach;
        Vec3 c = Vec3.atCenterOf(target);
        // Never stand on the block being mined when it is all that holds us up (a raft deck over water, a bridge).
        boolean unsafeTop = !PathFinder.solidAt(a.level(), target.below());
        Predicate<BlockPos> inReach = p -> !p.equals(target) && !p.above().equals(target)
                && !(unsafeTop && p.below().equals(target))
                && new Vec3(p.getX() + 0.5, p.getY() + 1.62, p.getZ() + 0.5).distanceToSqr(c) <= r2;
        // Prefer a spot out of the water: breaking is five times slower with the eyes under water and five times again
        // when floating instead of standing, and the air runs out. Only if there is none, any spot in reach.
        MoveTask m = new MoveTask(a, p -> inReach.test(p) && !wet(a, p) && !wet(a, p.above()), target, false);
        m.fallbackGoal = inReach;
        return m;
    }

    @Override
    public String name() {
        return "move";
    }

    @Override
    public String progress() {
        return path == null ? "planning" : "waypoint " + idx + "/" + path.size() + ", distance " + Ser.round(Math.sqrt(bestDist));
    }

    /**
     * The block the feet are in, or the one above when the feet rest on top of that block's own collision (a slab or a
     * campfire: lower than a full block). Standing beside a fence or wall inside its block cell is not standing on it.
     */
    private BlockPos feetNode() {
        Player p = a.player();
        BlockPos b = p.blockPosition();
        var level = a.level();
        if (!level.isLoaded(b)) return b;
        var shape = level.getBlockState(b).getCollisionShape(level, b);
        BlockPos n = !shape.isEmpty() && b.getY() + shape.max(net.minecraft.core.Direction.Axis.Y) <= p.getY() + 0.01 ? b.above() : b;
        if (PathFinder.standableAt(level, n)) return n;
        // The body (0.6 wide) can stand across a cell edge with its centre in a fence's or wall's cell: start from a
        // standable cell it overlaps instead, nearest first, or the first waypoint is a fence post it can never reach.
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (double dx : new double[] {-0.3, 0.3}) {
            for (double dz : new double[] {-0.3, 0.3}) {
                BlockPos c = BlockPos.containing(p.getX() + dx, n.getY(), p.getZ() + dz);
                if (c.equals(n) || !PathFinder.standableAt(level, c)) continue;
                double d = Vec3.atBottomCenterOf(c).distanceToSqr(p.position());
                if (d < bestD) {
                    bestD = d;
                    best = c;
                }
            }
        }
        return best != null ? best : n;
    }

    public boolean atGoal() {
        return goal.test(feetNode());
    }

    private void plan() {
        Player p = a.player();
        PathFinder.Result r = PathFinder.find(a.level(), feetNode(), goal, target, maxNodes);
        if (!r.complete() && fallbackGoal != null) {
            goal = fallbackGoal;
            fallbackGoal = null;
            r = PathFinder.find(a.level(), feetNode(), goal, target, maxNodes);
        }
        if (r.path().isEmpty() && !r.complete()) {
            JsonObject data = new JsonObject();
            data.addProperty("reason", r.failure());
            data.addProperty("nodes_searched", r.expanded());
            underwaterWarning(p, data);
            throw new RpcException(RpcException.ACTION_FAILED, "no path to " + target.toShortString()
                    + " (" + r.failure() + "); the area may be blocked, unloaded or need mining/bridging", data);
        }
        if (!r.complete()) {
            // Partial path: only keep going while each new plan ends meaningfully closer to the target.
            BlockPos end = r.path().get(r.path().size() - 1);
            double endDist = Math.sqrt(end.distSqr(target));
            if (endDist >= lastPartialEnd - 1.0 || end.equals(feetNode())) {
                a.stopMoving();
                JsonObject data = new JsonObject();
                data.addProperty("reason", "unreachable");
                data.addProperty("closest_distance", Ser.round(Math.min(endDist, lastPartialEnd)));
                data.add("closest_pos", Ser.pos(end));
                throw new RpcException(RpcException.ACTION_FAILED, "cannot get closer than " + Ser.round(Math.min(endDist, lastPartialEnd))
                        + " blocks to " + target.toShortString() + " by walking; mine a way, build up, or choose another target", data);
            }
            lastPartialEnd = endDist;
        }
        path = r.path();
        complete = r.complete();
        idx = 0;
        lastProgress = ticks;
    }

    @Override
    public @Nullable Object tick(int tick) {
        ticks = tick;
        Player p = a.player();
        if (tick <= 1) screenAtStart = a.openScreen();
        String screen = a.openScreen();
        if (screen != null && !screen.equals(screenAtStart)) {
            // Walking into a portal, a trigger block or a mod's prompt opened a GUI: report it rather than "stuck".
            a.stopMoving();
            throw RpcException.failed("screen_opened", "stopped: the screen '" + screen + "' opened near "
                    + p.blockPosition().toShortString() + "; read it with screen_get");
        }
        if (atGoal()) {
            // Arriving by a jump (onto a slab, up a step): land before reporting, so the reported position is where
            // the agent stands and the next action does not start in mid-air.
            if (!p.onGround() && !p.isInWater() && !p.onClimbable() && !p.getAbilities().flying && landWait++ < 20) {
                a.stopMoving();
                return null;
            }
            return done();
        }
        landWait = 0;
        if (path == null) plan();

        Vec3 pos = p.position();
        bestDist = Math.min(bestDist, pos.distanceToSqr(Vec3.atBottomCenterOf(target)));
        while (idx < path.size()) {
            BlockPos w = path.get(idx);
            double dx = w.getX() + 0.5 - pos.x, dz = w.getZ() + 0.5 - pos.z;
            // Feet may be up to a block above the waypoint (slabs, falling), but not below it: a swimmer 0.9 under the
            // surface spot has not arrived and must keep swimming up.
            double dy = pos.y - floorY(w);
            if (dx * dx + dz * dz < 0.35 * 0.35 && dy > -0.4 && dy < 1.1) {
                idx++;
                lastProgress = tick;
            } else {
                break;
            }
        }
        if (idx >= path.size()) {
            if (complete) {
                a.stopMoving();
                if (atGoal() || tick - lastProgress > 10) return done();
                return null;
            }
            replan("partial path ended");
            return null;
        }
        if (tick - lastProgress > 50) {
            replan("stuck");
            return null;
        }

        BlockPos w = path.get(idx);
        double dx = w.getX() + 0.5 - pos.x, dz = w.getZ() + 0.5 - pos.z;
        float yaw = (float) (Mth.atan2(dz, dx) * (180F / Math.PI)) - 90F;
        a.setRotation(Mth.wrapDegrees(yaw), 0);
        boolean up = floorY(w) > pos.y + 0.4;
        boolean jump = (up && (p.onGround() || p.isInWater() || p.onClimbable()))
                || (p.horizontalCollision && p.onGround())
                || (p.isInWater() && w.getY() >= pos.y - 0.2);
        double horiz = Math.sqrt(dx * dx + dz * dz);
        // Slow down for the last step to avoid overshooting drops/edges.
        float forward = horiz < 0.6 && !up ? 0.5f : 1f;
        a.move(forward, 0, jump, false, sprint && horiz > 3);
        return null;
    }

    /**
     * Where feet rest at a waypoint: the top of what is under it. A slab, campfire or trapdoor tops out below the waypoint's
     * own block, so judging by the block alone, a player standing on one never "reached" it (only mid-jump).
     */
    private double floorY(BlockPos w) {
        var level = a.level();
        BlockPos b = w.below();
        if (!level.isLoaded(b)) return w.getY();
        var shape = level.getBlockState(b).getCollisionShape(level, b);
        if (shape.isEmpty()) return w.getY();
        double top = shape.max(net.minecraft.core.Direction.Axis.Y);
        return top < 1.0 ? b.getY() + top : w.getY();
    }

    private int landWait;

    private void replan(String why) {
        if (++repaths > 6) {
            JsonObject data = dev.allay.bridge.Json.obj("reason", "stuck");
            underwaterWarning(a.player(), data);
            String next = path != null && idx < path.size() ? path.get(idx).toShortString() : null;
            if (next != null) data.add("next_waypoint", Ser.pos(path.get(idx)));
            throw new RpcException(RpcException.ACTION_FAILED, "movement got stuck (" + why + ") near "
                    + a.player().blockPosition().toShortString() + (next == null ? "" : ", could not reach " + next), data);
        }
        a.stopMoving();
        path = null;
    }

    private JsonObject done() {
        a.stopMoving();
        JsonObject o = new JsonObject();
        o.addProperty("arrived", atGoal());
        o.add("pos", Ser.vec(a.player().position()));
        o.addProperty("distance_to_target", Ser.round(Math.sqrt(feetNode().distSqr(target))));
        if (!atGoal()) o.addProperty("note", "stopped at the closest reachable point");
        underwaterWarning(a.player(), o);
        o.addProperty("ticks", ticks);
        if (repaths > 0) o.addProperty("repaths", repaths);
        return o;
    }

    /** Ending a move with the head underwater is how agents drown while thinking: say so. */
    public static void underwaterWarning(net.minecraft.world.entity.player.Player p, JsonObject o) {
        if (!p.isUnderWater()) return;
        o.addProperty("underwater", true);
        o.addProperty("air", p.getAirSupply() + "/" + p.getMaxAirSupply());
        o.addProperty("warning", "your head is under water: move to a spot above the surface before air runs out");
    }

    @Override
    public void onStop() {
        a.stopMoving();
    }
}

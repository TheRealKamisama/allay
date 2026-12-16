package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.PathFinder;
import dev.allay.actor.TaskRunner;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Flies through open air the way a player does (creative mode, or a server or item that allows flight): walk keys to move,
 * jump to rise, sneak to sink. Never grants flight, and never breaks or places blocks.
 */
public final class FlyTask implements TaskRunner.Task {
    /** Flying keeps 60% of its vertical speed from one tick to the next. */
    private static final double DRAG_Y = 0.6;
    /** Hover this far above a cell's floor: touching the ground ends the flight. */
    private static final double HOVER = 0.2;

    private final Actor a;
    private BlockPos target;
    private final double range;
    private final boolean land;
    private @Nullable List<BlockPos> path;
    private boolean complete;
    private int idx;
    private int replans;
    private int lastProgress;
    private double bestDist = Double.MAX_VALUE;
    private boolean landing;
    private int landingSince;
    private int takeOffs;
    private int jumpReleasedAt = -100;
    private boolean jumping;

    public FlyTask(Actor a, BlockPos target, double range, boolean land) {
        this.a = a;
        this.target = target.immutable();
        this.range = range;
        this.land = land;
        if (!a.canMove()) throw RpcException.unavailable("this actor cannot be moved from here");
        if (!a.player().mayFly()) {
            throw RpcException.failed("cannot_fly", "this player is not allowed to fly (player_state has no may_fly). Creative mode, some "
                    + "items and some servers' commands allow it; otherwise walk with action_move_to");
        }
    }

    @Override
    public String name() {
        return "fly_to";
    }

    @Override
    public String progress() {
        return landing ? "landing" : path == null ? "planning" : "waypoint " + idx + "/" + path.size() + ", "
                + Ser.round(Math.sqrt(bestDist)) + " blocks to go";
    }

    private BlockPos feet() {
        Player p = a.player();
        BlockPos b = p.blockPosition();
        // Close under the cell border with the head room above: the cell the body is really in.
        return !PathFinder.fitsAt(a.level(), b) && PathFinder.fitsAt(a.level(), b.above()) ? b.above() : b;
    }

    private boolean atGoal() {
        Player p = a.player();
        double dy = p.getY() - target.getY();
        if (range < 1) {
            double dx = p.getX() - (target.getX() + 0.5), dz = p.getZ() - (target.getZ() + 0.5);
            return dx * dx + dz * dz < 0.3 * 0.3 && dy > -0.3 && dy < 0.7;
        }
        // By cells, as the route is planned, or it could end a hair outside the range.
        return feet().distSqr(target) <= range * range + 1e-6;
    }

    @Override
    public @Nullable Object tick(int tick) {
        Player p = a.player();
        if (!p.mayFly()) throw RpcException.failed("cannot_fly", "flight was taken away (by the server, or the item ran out) near " + p.blockPosition().toShortString());
        if (landing) return land(p, tick);
        Vec3 v = p.getDeltaMovement();
        if (atGoal()) {
            if (land) {
                landing = true;
                landingSince = tick;
                return null;
            }
            // Come to rest first, or the momentum carries on for blocks after the report.
            if (v.horizontalDistance() < 0.03 && Math.abs(v.y) < 0.05 && p.getAbilities().flying) return done(tick);
        }
        if (!p.getAbilities().flying) {
            // On the ground the game ends a flight at once: hop first, then let go at the top.
            if (++takeOffs > 100) throw RpcException.failed("cannot_take_off", "could not take off at " + p.blockPosition().toShortString() + ": no room to rise?");
            if (p.onGround()) {
                a.move(0, 0, true, false, false);
                return null;
            }
            a.stopMoving();
            jumpReleasedAt = tick;
            a.setFlying(true);
            return null;
        }
        if (path == null) plan(p, tick);
        double d = p.position().distanceToSqr(Vec3.atBottomCenterOf(target));
        if (d < bestDist - 0.1) {
            bestDist = d;
            lastProgress = tick;
        }
        while (idx < path.size() - 1 && near(p, path.get(idx), 0.35)) {
            idx++;
            lastProgress = tick;
        }
        if (idx == path.size() - 1 && !complete && near(p, path.get(idx), 0.5)) {
            path = null;
            return null;
        }
        if (tick - lastProgress > 80) {
            if (++replans > 4) {
                throw RpcException.failed("stuck", "got stuck flying near " + p.blockPosition().toShortString());
            }
            path = null;
            lastProgress = tick;
            return null;
        }
        // Head for the furthest waypoint the body can reach in a straight line.
        int to = idx;
        for (int i = Math.min(path.size() - 1, idx + 48); i > idx; i--) {
            if (clear(p, path.get(i))) {
                to = i;
                break;
            }
        }
        idx = to;
        steer(p, path.get(to), tick);
        return null;
    }

    private boolean near(Player p, BlockPos w, double r) {
        double dx = w.getX() + 0.5 - p.getX(), dz = w.getZ() + 0.5 - p.getZ(), dy = w.getY() + HOVER - p.getY();
        return dx * dx + dz * dz < r * r && Math.abs(dy) < 0.5;
    }

    /** Whether the body, moved in a straight line to the waypoint, touches nothing and crosses nothing harmful. */
    private boolean clear(Player p, BlockPos w) {
        Vec3 from = p.position(), by = new Vec3(w.getX() + 0.5, w.getY() + HOVER, w.getZ() + 0.5).subtract(from);
        int steps = Math.max(1, (int) Math.ceil(by.length() / 0.4));
        AABB box = p.getBoundingBox().deflate(0.01);
        for (int i = 1; i <= steps; i++) {
            Vec3 o = by.scale(i / (double) steps);
            if (!a.level().noCollision(p, box.move(o))) return false;
            BlockPos at = BlockPos.containing(from.add(o));
            if (!PathFinder.fitsAt(a.level(), at)) return false;
        }
        return true;
    }

    private void steer(Player p, BlockPos w, int tick) {
        double dx = w.getX() + 0.5 - p.getX(), dz = w.getZ() + 0.5 - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        Vec3 v = p.getDeltaMovement();
        double accel = Math.max(0.005, p.getAbilities().getFlyingSpeed() * 0.98);
        // The speed from which the distance left is still enough to stop in (drag helps, so this errs on the slow side).
        double want = Math.min(Math.sqrt(2 * accel * 0.8 * dist), dist * 0.5);
        double ax = (dist < 1e-4 ? 0 : dx / dist * want) - v.x, az = (dist < 1e-4 ? 0 : dz / dist * want) - v.z;
        float yaw = dist > 0.6 ? Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * (180F / Math.PI)) - 90F) : p.getYRot();
        a.setRotation(yaw, 0);
        // Thrust wanted in world axes, turned into walk keys for where the player looks.
        double len = Math.sqrt(ax * ax + az * az), scale = Math.min(1, len / accel) / Math.max(len, 1e-6);
        double s = Math.sin(Math.toRadians(yaw)), c = Math.cos(Math.toRadians(yaw));
        float forward = (float) ((-ax * s + az * c) * scale), strafe = (float) ((ax * c + az * s) * scale);
        // Vertical: where the body coasts to if both keys are released now.
        double rest = p.getY() + v.y / (1 - DRAG_Y), goal = w.getY() + HOVER;
        boolean up = rest < goal - 0.12, down = rest > goal + 0.3;
        // Two jump presses within 7 ticks switch flying off in the game.
        if (up && !jumping && tick - jumpReleasedAt < 8) up = false;
        if (jumping && !up) jumpReleasedAt = tick;
        jumping = up;
        a.move(forward, strafe, up, down, false);
    }

    private void plan(Player p, int tick) {
        BlockPos to = target;
        if (a.level().isLoaded(target) && !PathFinder.fitsAt(a.level(), target)) {
            // Agents often give the block to land on.
            for (int i = 0; i < 2 && !PathFinder.fitsAt(a.level(), to); i++) to = to.above();
        }
        target = to;
        BlockPos goal = to;
        double r2 = range < 1 ? 0 : range * range;
        PathFinder.Result r = PathFinder.findFlight(a.level(), feet(), q -> q.distSqr(goal) <= r2 + 1e-6, goal, 20_000);
        BlockPos end = r.path().isEmpty() ? feet() : r.path().get(r.path().size() - 1);
        // Part of the way is fine while each leg ends clearly closer (a destination beyond the loaded chunks).
        if (!r.complete() && (r.path().size() < 2 || end.distSqr(goal) >= feet().distSqr(goal) - 4)) {
            a.stopMoving();
            JsonObject d = new JsonObject();
            d.addProperty("nodes_searched", r.expanded());
            d.add("closest_pos", Ser.pos(end));
            throw RpcException.failed(String.valueOf(r.failure()), "no way through the air to " + target.toShortString()
                    + " (" + r.failure() + "); it may be walled in or not loaded", d);
        }
        path = r.path();
        complete = r.complete();
        idx = Math.min(1, path.size() - 1);
        lastProgress = tick;
    }

    private @Nullable Object land(Player p, int tick) {
        if (p.onGround() || p.isInWater()) {
            a.setFlying(false);
            a.stopMoving();
            return done(tick);
        }
        if (landingSince == tick - 1) {
            Landing l = Landing.below(a.level(), p.blockPosition());
            if (l.lava() || !l.known()) {
                throw RpcException.failed("cannot_land", "reached " + p.blockPosition().toShortString() + " but did not land: below is "
                        + (l.lava() ? "lava" : "nothing that is loaded") + "; still flying");
            }
        }
        if (tick - landingSince > 400) throw RpcException.failed("cannot_land", "did not reach the ground; still at " + p.blockPosition().toShortString());
        a.move(0, 0, false, true, false);
        return null;
    }

    private JsonObject done(int tick) {
        a.stopMoving();
        Player p = a.player();
        JsonObject o = new JsonObject();
        o.addProperty("arrived", true);
        o.add("pos", Ser.vec(p.position()));
        o.addProperty("flying", p.getAbilities().flying);
        if (p.getAbilities().flying) o.addProperty("note", "hovering here; walking actions need the ground: fly with land=true to come down");
        o.addProperty("ticks", tick);
        return o;
    }

    @Override
    public void onStop() {
        a.stopMoving();
    }
}

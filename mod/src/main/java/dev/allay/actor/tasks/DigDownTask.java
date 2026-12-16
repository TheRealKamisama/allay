package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Player;
import org.jetbrains.annotations.Nullable;

/**
 * Digs a one-block shaft straight down under the player's feet: the counterpart of {@link PillarTask}. Looks at what is
 * under and beside every block before breaking it, and stops instead of falling into a cave or letting a fluid in.
 */
public final class DigDownTask implements TaskRunner.Task {
    /** Falls up to this many blocks do not hurt. */
    private static final int SAFE_FALL = 3;

    private final Actor a;
    private final int depth;
    private final boolean collect;
    private final boolean allowNoDrop;
    private int dug;
    private int startY;
    private int stepStart;
    private @Nullable MineTask mining;
    private @Nullable CollectTask collector;
    private String stopped = "done";
    private JsonObject detail = new JsonObject();
    private Map<String, Integer> before = Map.of();

    public DigDownTask(Actor a, int depth, boolean collect, boolean allowNoDrop) {
        this.a = a;
        this.depth = depth;
        this.collect = collect;
        this.allowNoDrop = allowNoDrop;
        if (!a.canMove()) throw RpcException.unavailable("this actor cannot be moved from here");
    }

    @Override
    public String name() {
        return "dig_down";
    }

    @Override
    public String progress() {
        return dug + "/" + depth + " blocks" + (mining != null ? ", " + mining.progress() : "");
    }

    @Override
    public @Nullable Object tick(int tick) throws Exception {
        Player p = a.player();
        if (tick <= 1) {
            startY = p.blockPosition().getY();
            before = Inv.counts(p);
        }
        if (collector != null) {
            return collector.tick(tick) instanceof JsonObject c ? done(c) : null;
        }
        if (mining != null) {
            try {
                if (mining.tick(tick) == null) return null;
                dug++;
                mining = null;
                stepStart = tick;
            } catch (RpcException e) {
                mining.onStop();
                mining = null;
                if (dug == 0) throw e;
                return stop(e.data() instanceof JsonObject d && d.has("reason") ? d.get("reason").getAsString() : "failed", e.getMessage());
            }
            return null;
        }
        if (dug >= depth) {
            // Land first: the drops come down with us.
            if (!p.onGround() && tick - stepStart < 40) return null;
            return finish();
        }
        if (!p.onGround()) {
            if (tick - stepStart > 60) {
                if (dug == 0) throw RpcException.failed("not_on_ground", "cannot dig down while falling, swimming or flying");
                return stop("not_on_ground", "did not land on solid ground");
            }
            a.stopMoving();
            return null;
        }
        BlockPos feet = BlockPos.containing(p.getX(), p.getY() + 1e-3, p.getZ());
        // What holds us up: the block under the feet, or the one the feet are in (a slab, a path, farmland).
        BlockPos floor = BlockPos.containing(p.getX(), p.getY() - 1e-3, p.getZ());
        if (!Centering.tick(a, feet, tick, stepStart)) return null;
        a.stopMoving();
        if (a.level().getBlockState(floor).getCollisionShape(a.level(), floor).isEmpty()) floor = p.getOnPos();
        String danger = danger(floor);
        if (danger != null) {
            if (dug == 0) throw RpcException.failed(stopped, danger, detail);
            return stop(stopped, danger);
        }
        mining = new MineTask(a, floor, false, false).allowNoDrop(allowNoDrop);
        return null;
    }

    /** Why breaking {@code floor} is a bad idea (sets {@link #stopped} and {@link #detail}), or null. */
    private @Nullable String danger(BlockPos floor) {
        for (Direction d : Direction.values()) {
            if (d == Direction.UP) continue;
            BlockPos n = floor.relative(d);
            if (!a.level().isLoaded(n)) continue;
            var f = a.level().getFluidState(n);
            if (f.isEmpty()) continue;
            stopped = "fluid";
            detail.addProperty("fluid", BuiltInRegistries.FLUID.getKey(f.getType()).toString());
            detail.add("fluid_pos", Ser.pos(n));
            return Ser.id(a.level().getBlockState(n)) + " at " + n.toShortString() + " is " + (d == Direction.DOWN ? "under" : "beside")
                    + " the next block and would " + (d == Direction.DOWN ? "catch you" : "flow into the shaft")
                    + "; dig somewhere else, or put a block there first";
        }
        Landing l = Landing.below(a.level(), floor);
        if (l.blocks() <= SAFE_FALL && l.known() && l.fluid() == null) return null;
        stopped = "would_fall";
        l.describe(detail);
        return "under the next block is open space: breaking it drops you " + l.text()
                + "; action_mine it with approach=false if you want that, or go another way";
    }

    private @Nullable Object stop(String reason, String why) {
        stopped = reason;
        detail.addProperty("why", why);
        return finish();
    }

    private @Nullable Object finish() {
        a.stopMoving();
        if (!collect) return done(new JsonObject());
        // Nearly all drops were picked up on the way down.
        collector = new CollectTask(a, a.player().position(), 2.5, 100);
        return null;
    }

    private JsonObject done(JsonObject collected) {
        a.stopMoving();
        Player p = a.player();
        JsonObject o = new JsonObject();
        o.addProperty("dug", dug);
        o.addProperty("stopped", stopped);
        for (var e : detail.entrySet()) o.add(e.getKey(), e.getValue());
        o.add("pos", Ser.vec(p.position()));
        o.addProperty("depth_gained", startY - p.blockPosition().getY());
        o.add("inventory_change", Inv.diff(before, Inv.counts(p)));
        for (String k : new String[] {"items_left_behind", "items_left", "inventory_full"}) {
            if (collected.has(k)) o.add(k, collected.get(k));
        }
        return o;
    }

    @Override
    public boolean interruptible() {
        return true;
    }

    @Override
    public void onPause() {
        a.stopBreaking();
        a.stopMoving();
    }

    @Override
    public void onStop() {
        if (mining != null) mining.onStop();
        if (collector != null) collector.onStop();
        a.stopMoving();
    }
}

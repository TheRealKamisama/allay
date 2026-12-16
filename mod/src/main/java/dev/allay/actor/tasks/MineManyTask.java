package dev.allay.actor.tasks;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.api.BlockScan;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/** Repeatedly mines the nearest matching block around an anchor: "get 8 logs", "mine the iron ore here". */
public final class MineManyTask implements TaskRunner.Task {
    private final Actor a;
    private final Predicate<BlockState> match;
    private final BlockPos anchor;
    private final int radius;
    private final int count;
    private final boolean collect;
    private @Nullable MineTask current;
    private final Set<BlockPos> tried = new HashSet<>();
    private final Set<BlockPos> unreachable = new HashSet<>();
    private @Nullable RpcException firstUnreachable;
    private @Nullable BlockPos target;
    private int searches;
    private final boolean approach;
    private final JsonArray failures = new JsonArray();
    private int mined;
    private int leftBehind;
    private Map<String, Integer> before = Map.of();
    private boolean startedInv;

    public MineManyTask(Actor a, Predicate<BlockState> match, BlockPos anchor, int radius, int count, boolean collect, boolean approach) {
        this.a = a;
        this.match = match;
        this.anchor = anchor.immutable();
        this.radius = radius;
        this.count = count;
        this.collect = collect;
        this.approach = approach;
    }

    @Override
    public String name() {
        return "mine_many";
    }

    @Override
    public String progress() {
        return mined + "/" + count + " mined";
    }

    /** Reasons that mean "cannot get there", as opposed to a block that will not break. */
    private static final Set<String> NO_WAY = Set.of("no_path", "search_limit", "unreachable", "buried", "nowhere_to_stand", "stuck", "would_fall");
    /** Searches that came up empty before giving up: each costs thousands of nodes and the next patch is usually no better. */
    private static final int MAX_SEARCHES = 4, MAX_FAILURES = 8;

    @Override
    public @Nullable Object tick(int tick) {
        if (!startedInv) {
            before = Inv.counts(a.player());
            startedInv = true;
        }
        if (current == null) {
            if (mined >= count) return result("");
            target = searches >= MAX_SEARCHES ? nearest(true) : nearest(false);
            if (target == null) return result(unreachable.isEmpty() ? "no more matching blocks within radius " + radius
                    : "the matching blocks that are left cannot be walked to");
            current = new MineTask(a, target, approach, collect).searchAtMost(12_000);
        }
        try {
            Object r = current.tick(tick);
            if (r != null) {
                mined++;
                if (r instanceof JsonObject o && o.has("items_left_behind")) leftBehind += o.get("items_left_behind").getAsInt();
                if (r instanceof JsonObject o && o.has("drops_lost")) dropsLost += o.getAsJsonArray("drops_lost").size();
                if (r instanceof JsonObject o && o.has("inventory_full")) inventoryFull = true;
                current = null;
            }
        } catch (RpcException e) {
            current.onStop();
            current = null;
            JsonObject data = e.data() instanceof JsonObject d ? d : new JsonObject();
            String reason = data.has("reason") ? data.get("reason").getAsString() : "";
            if (NO_WAY.contains(reason)) {
                if (firstUnreachable == null) firstUnreachable = e;
                if (!data.has("nodes_searched") || data.get("nodes_searched").getAsInt() > 0) searches++;
                giveUpAround(target);
                // Worth another go if mining the others brings it into reach.
                if (!MineTask.inReach(a.player(), target)) tried.remove(target);
                return null;
            }
            failures.add(e.getMessage());
            if (failures.size() > MAX_FAILURES) {
                if (mined == 0) throw RpcException.failed("too_many_failures", "gave up after repeated failures: " + failures);
                return result("gave up after repeated failures");
            }
        } catch (Exception e) {
            throw new RpcException(RpcException.INTERNAL, e.toString());
        }
        return null;
    }

    /** What keeps us from one block of a patch keeps us from the ones around it: try the next patch, not the next block. */
    private void giveUpAround(BlockPos p) {
        unreachable.add(p);
        BlockScan.scan(a.level(), p.offset(-3, -3, -3), p.offset(3, 3, 3), match, (q, st) -> {
            if (match.test(st)) unreachable.add(q.immutable());
            return true;
        });
    }

    /** The next block: one already in reach if there is any (no walk needed), else the nearest that is not given up on. */
    private @Nullable BlockPos nearest(boolean inReachOnly) {
        var p = a.player();
        BlockPos from = p.blockPosition();
        BlockPos[] best = {null};
        double[] bestD = {Double.MAX_VALUE};
        BlockScan.scan(a.level(), anchor.offset(-radius, -radius, -radius), anchor.offset(radius, radius, radius), match, (q, st) -> {
            if (!match.test(st) || tried.contains(q)) return true;
            boolean near = MineTask.inReach(p, q) && !q.equals(from.below());
            if (!near && (inReachOnly || !approach || unreachable.contains(q))) return true;
            double d = q.distSqr(from) + (near ? 0 : 1e6);
            if (d < bestD[0]) {
                bestD[0] = d;
                best[0] = q.immutable();
            }
            return true;
        });
        // Once each: a block that failed for another reason than the way there is not worth a second go.
        if (best[0] != null) tried.add(best[0]);
        return best[0];
    }

    /** The nearest block we could not get to, for the report. */
    private @Nullable BlockPos nearestUnreachable() {
        BlockPos from = a.player().blockPosition();
        return unreachable.stream().filter(q -> a.level().isLoaded(q) && match.test(a.level().getBlockState(q)))
                .min(java.util.Comparator.comparingDouble(q -> q.distSqr(from))).orElse(null);
    }

    private int dropsLost;
    private boolean inventoryFull;

    /** @param why why it stopped short, or "" when all were mined */
    private JsonObject result(String why) {
        JsonObject o = new JsonObject();
        o.addProperty("mined", mined);
        o.addProperty("requested", count);
        if (!why.isEmpty()) o.addProperty("stopped", why);
        BlockPos lost = mined < count ? nearestUnreachable() : null;
        if (lost != null) {
            JsonObject u = new JsonObject();
            u.addProperty("blocks", unreachable.size());
            u.add("nearest", Ser.pos(lost));
            if (firstUnreachable != null) u.addProperty("error", firstUnreachable.getMessage());
            u.addProperty("hint", "dig to them: action_dig_down from the surface above, or action_mine what is in between; then call this again");
            o.add("unreachable", u);
        }
        if (!failures.isEmpty()) o.add("failures", failures);
        if (leftBehind > 0) o.addProperty("note", "some drops were left on the ground (unreachable); check world_entities types ['minecraft:item']");
        if (inventoryFull) {
            o.addProperty("inventory_full", true);
            o.addProperty("note", "the inventory is full: drops were left on the ground (drop or store items, then action_collect_items)");
        } else if (dropsLost > 0) {
            o.addProperty("drops_lost", dropsLost);
            o.addProperty("note", "some drops sank, fell or drifted out of reach; check world_entities types ['minecraft:item']");
        }
        o.add("inventory_change", Inv.diff(before, Inv.counts(a.player())));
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
        if (current != null) current.onStop();
        a.stopMoving();
    }
}

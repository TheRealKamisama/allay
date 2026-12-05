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
    private final Set<BlockPos> skip = new HashSet<>();
    private final JsonArray failures = new JsonArray();
    private int mined;
    private int leftBehind;
    private Map<String, Integer> before = Map.of();
    private boolean startedInv;

    public MineManyTask(Actor a, Predicate<BlockState> match, BlockPos anchor, int radius, int count, boolean collect) {
        this.a = a;
        this.match = match;
        this.anchor = anchor.immutable();
        this.radius = radius;
        this.count = count;
        this.collect = collect;
    }

    @Override
    public String name() {
        return "mine_many";
    }

    @Override
    public String progress() {
        return mined + "/" + count + " mined";
    }

    @Override
    public @Nullable Object tick(int tick) {
        if (!startedInv) {
            before = Inv.counts(a.player());
            startedInv = true;
        }
        if (current == null) {
            if (mined >= count) return result(false);
            BlockPos next = nearest();
            if (next == null) return result(true);
            current = new MineTask(a, next, true, collect);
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
            failures.add(e.getMessage());
            current = null;
            if (failures.size() > 8) throw RpcException.failed("too_many_failures", "gave up after repeated failures: " + failures);
        } catch (Exception e) {
            throw new RpcException(RpcException.INTERNAL, e.toString());
        }
        return null;
    }

    private @Nullable BlockPos nearest() {
        BlockPos from = a.player().blockPosition();
        BlockPos[] best = {null};
        double[] bestD = {Double.MAX_VALUE};
        BlockScan.scan(a.level(), anchor.offset(-radius, -radius, -radius), anchor.offset(radius, radius, radius), match, (p, st) -> {
            if (match.test(st) && !skip.contains(p)) {
                double d = p.distSqr(from);
                if (d < bestD[0]) {
                    bestD[0] = d;
                    best[0] = p.immutable();
                }
            }
            return true;
        });
        if (best[0] != null) skip.add(best[0]);
        return best[0];
    }

    private int dropsLost;
    private boolean inventoryFull;

    private JsonObject result(boolean exhausted) {
        JsonObject o = new JsonObject();
        o.addProperty("mined", mined);
        o.addProperty("requested", count);
        if (exhausted) o.addProperty("note", "no more matching blocks within radius " + radius);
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
    public void onStop() {
        if (current != null) current.onStop();
        a.stopMoving();
    }
}

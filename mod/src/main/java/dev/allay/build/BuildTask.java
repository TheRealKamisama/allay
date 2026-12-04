package dev.allay.build;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.actor.tasks.MineTask;
import dev.allay.actor.tasks.PlaceTask;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/** Builds a {@link Blueprint} block by block with normal player placement (and mining, where asked). */
public final class BuildTask implements TaskRunner.Task {
    private final Actor a;
    private final BlockPos origin;
    private final Blueprint bp;
    private final boolean replace;
    private int index;
    private @Nullable TaskRunner.Task current;
    private boolean currentIsMine;
    private int placed;
    private int alreadyThere;
    private final Map<String, Integer> missing = new TreeMap<>();
    private final JsonArray conflicts = new JsonArray();
    private final JsonArray failures = new JsonArray();
    private int misoriented;

    public BuildTask(Actor a, BlockPos origin, Blueprint bp, boolean replace) {
        this.a = a;
        this.origin = origin.immutable();
        this.bp = bp;
        this.replace = replace;
    }

    @Override
    public String name() {
        return "build";
    }

    @Override
    public String progress() {
        return index + "/" + bp.entries().size() + " blocks handled, " + placed + " placed";
    }

    @Override
    public @Nullable Object tick(int tick) {
        if (current != null) {
            try {
                Object r = current.tick(tick);
                if (r == null) return null;
                if (!currentIsMine) {
                    placed++;
                    if (r instanceof JsonObject o && o.has("orientation_matches")) misoriented++;
                    index++;
                }
                // After mining a wrong block, the same entry is visited again to place the right one.
                current = null;
            } catch (RpcException e) {
                current.onStop();
                current = null;
                if (failures.size() < 20) failures.add(Ser.pos(origin.offset(bp.entries().get(index).rel())).toString() + ": " + e.getMessage());
                index++;
                if (failures.size() >= 20 && placed == 0) throw RpcException.failed("build_failing", "every placement fails; first errors: " + failures);
            } catch (Exception e) {
                throw new RpcException(RpcException.INTERNAL, e.toString());
            }
            return null;
        }
        // Skip ahead over entries that need nothing, a few per tick to stay cheap.
        for (int budget = 0; budget < 64 && index < bp.entries().size(); budget++) {
            Blueprint.Entry e = bp.entries().get(index);
            BlockPos pos = origin.offset(e.rel());
            if (!a.level().isLoaded(pos)) throw RpcException.failed("unloaded", "part of the build area is not loaded: " + pos.toShortString());
            BlockState have = a.level().getBlockState(pos);
            if (Blueprint.matches(have, e.state())) {
                if (!e.state().isAir()) alreadyThere++;
                index++;
                continue;
            }
            if (!have.isAir() && !have.canBeReplaced()) {
                if (!replace && !e.state().isAir()) {
                    if (conflicts.size() < 20) conflicts.add(Ser.pos(pos).toString() + " has " + Ser.id(have));
                    index++;
                    continue;
                }
                current = new MineTask(a, pos, true, true);
                currentIsMine = true;
                return null;
            }
            if (e.state().isAir()) {
                index++;
                continue;
            }
            Item item = e.state().getBlock().asItem();
            if (item == Items.AIR) {
                missing.merge(Ser.id(e.state()) + " (no item form)", 1, Integer::sum);
                index++;
                continue;
            }
            if (Inv.find(a.player(), s -> s.is(item)) < 0) {
                missing.merge(BuiltInRegistries.ITEM.getKey(item).toString(), 1, Integer::sum);
                index++;
                continue;
            }
            current = new PlaceTask(a, pos, s -> s.is(item), null, true).withWanted(e.state());
            currentIsMine = false;
            return null;
        }
        if (index < bp.entries().size()) return null;
        JsonObject o = new JsonObject();
        o.addProperty("placed", placed);
        o.addProperty("already_correct", alreadyThere);
        o.addProperty("total", bp.entries().size());
        if (misoriented > 0) o.addProperty("wrong_orientation", misoriented);
        if (!missing.isEmpty()) {
            JsonObject m = new JsonObject();
            missing.forEach(m::addProperty);
            o.add("missing_items", m);
        }
        if (!conflicts.isEmpty()) {
            o.add("conflicts", conflicts);
            o.addProperty("note", "occupied positions were skipped; pass replace=true to mine them");
        }
        if (!failures.isEmpty()) o.add("failures", failures);
        return o;
    }

    @Override
    public void onStop() {
        if (current != null) current.onStop();
        a.stopMoving();
    }
}

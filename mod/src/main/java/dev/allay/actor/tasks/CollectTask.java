package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.TaskRunner;
import java.util.Comparator;
import java.util.List;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Walks over item entities near a point until none are left (or the time budget is used up). */
public final class CollectTask implements TaskRunner.Task {
    private final Actor a;
    private final Vec3 center;
    private final double radius;
    private final int maxTicks;
    private @Nullable MoveTask move;
    private @Nullable ItemEntity chasing;
    private int start = -1;
    private int idleSince = -1;
    private boolean timedOut;
    private java.util.Map<String, Integer> before = java.util.Map.of();
    private final java.util.Set<Integer> unreachable = new java.util.HashSet<>();

    private final java.util.Map<Integer, ItemEntity> seen = new java.util.HashMap<>();
    private final java.util.Set<Integer> noRoom = new java.util.HashSet<>();

    /** Only items matching this are collected (null: all). */
    private @Nullable java.util.function.Predicate<net.minecraft.world.item.ItemStack> filter;

    public CollectTask only(@Nullable java.util.function.Predicate<net.minecraft.world.item.ItemStack> filter) {
        this.filter = filter;
        return this;
    }

    public CollectTask(Actor a, Vec3 center, double radius, int maxTicks) {
        this.a = a;
        this.center = center;
        this.radius = radius;
        this.maxTicks = maxTicks;
    }

    @Override
    public String name() {
        return "collect";
    }

    @Override
    public @Nullable Object tick(int tick) {
        if (start < 0) {
            start = tick;
            before = dev.allay.actor.Inv.counts(a.player());
        }
        if (!a.canMove()) return finish();
        if (tick - start > maxTicks) {
            timedOut = true;
            return finish();
        }
        List<ItemEntity> items = a.level().getEntitiesOfClass(ItemEntity.class, new AABB(center, center).inflate(radius),
                e -> e.isAlive() && !unreachable.contains(e.getId()) && (filter == null || filter.test(e.getItem())));
        // Items the inventory cannot take are left alone (walking onto them would pick nothing up).
        items.removeIf(e -> {
            if (dev.allay.actor.Inv.fits(a.player(), e.getItem())) return false;
            noRoom.add(e.getId());
            return true;
        });
        for (ItemEntity e : items) seen.putIfAbsent(e.getId(), e);
        if (items.isEmpty()) {
            if (idleSince < 0) idleSince = tick;
            // give freshly broken blocks a moment to drop
            return tick - idleSince > 6 ? finish() : null;
        }
        idleSince = -1;
        ItemEntity nearest = items.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(a.player()))).get();
        if (nearest != chasing || move == null) {
            chasing = nearest;
            // Pickup reaches ~1 block around the player; a small search keeps hopeless items cheap.
            move = MoveTask.near(a, nearest.blockPosition(), 1.0, false, 3_000);
        }
        try {
            if (move.tick(tick) != null) move = null;
        } catch (RuntimeException noPath) {
            // Can't reach that item: skip it and try the others.
            unreachable.add(nearest.getId());
            move = null;
        }
        return null;
    }

    private JsonObject finish() {
        a.stopMoving();
        JsonObject o = new JsonObject();
        o.addProperty("done", true);
        JsonObject got = dev.allay.actor.Inv.diff(before, dev.allay.actor.Inv.counts(a.player()));
        if (!got.isEmpty()) o.add("collected", got);
        AABB area = new AABB(center, center).inflate(radius);
        int left = a.level().getEntitiesOfClass(ItemEntity.class, area,
                e -> e.isAlive() && (filter == null || filter.test(e.getItem()))).size();
        if (left > 0) {
            o.addProperty("items_left_behind", left);
            o.addProperty("note", timedOut
                    ? "ran out of time before picking up everything; action_collect_items picks up the rest"
                    : "some drops could not be reached (walled in or out of reach); see world_entities");
        }
        // Drops that left the area while we chased them: sinking in water, falling off an edge, carried by a current.
        com.google.gson.JsonArray gone = new com.google.gson.JsonArray();
        for (ItemEntity e : seen.values()) {
            if (e.isAlive() && !area.contains(e.position()) && gone.size() < 5) {
                gone.add(dev.allay.bridge.Json.obj("item", dev.allay.api.Ser.id(e.getItem()), "count", e.getItem().getCount(),
                        "pos", dev.allay.api.Ser.vec(e.position())));
            }
        }
        if (!noRoom.isEmpty()) {
            o.addProperty("inventory_full", true);
            o.addProperty("note", noRoom.size() + " drop(s) left on the ground: the inventory is full (drop or store items, then action_collect_items)");
        }
        if (!gone.isEmpty()) {
            o.add("drops_lost", gone);
            o.addProperty("note", "some drops sank, fell or drifted out of reach (positions in drops_lost)");
        }
        return o;
    }

    @Override
    public void onStop() {
        a.stopMoving();
    }
}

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
    /** Drops given up on, by entity id, with the reason: "out_of_reach" or "not_picked_up". */
    private final java.util.Map<Integer, String> skipped = new java.util.HashMap<>();
    /** Ticks the drop being chased has been in pickup range without being picked up. */
    private int touching;
    private Vec3 plannedFor = Vec3.ZERO;
    private int walks;

    /** A freshly thrown item can be picked up after 40 ticks; one still there later is reserved for someone else. */
    private static final int MAX_TOUCHING = 60;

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
    public String progress() {
        ItemEntity e = chasing;
        if (e == null) return "looking for drops";
        return dev.allay.api.Ser.id(e.getItem()) + " at " + e.blockPosition().toShortString() + ", "
                + dev.allay.api.Ser.round(e.distanceTo(a.player())) + " blocks away"
                + (skipped.isEmpty() ? "" : "; " + skipped.size() + " given up on");
    }

    private void skip(ItemEntity e, String why) {
        skipped.put(e.getId(), why);
        a.stopMoving();
        move = null;
        chasing = null;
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
                e -> e.isAlive() && !skipped.containsKey(e.getId()) && (filter == null || filter.test(e.getItem())));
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
        if (nearest != chasing) {
            chasing = nearest;
            move = null;
            touching = 0;
            walks = 0;
        }
        if (MoveTask.inPickupRange(a.player(), nearest)) {
            // Close enough: the game picks it up by itself once the drop's pickup delay is over.
            if (move != null) a.stopMoving();
            move = null;
            if (++touching > MAX_TOUCHING) skip(nearest, "not_picked_up");
            return null;
        }
        if (move == null) {
            // A drop that stays put gets one walk; one that drifts (in water) a few.
            if (walks > 0 && (walks >= 4 || nearest.position().distanceTo(plannedFor) < 0.5)) {
                skip(nearest, "out_of_reach");
                return null;
            }
            walks++;
            plannedFor = nearest.position();
            move = MoveTask.toPickUp(a, nearest, 3_000); // a small search keeps hopeless drops cheap
        }
        try {
            if (move.tick(tick) != null) move = null;
        } catch (RuntimeException noPath) {
            skip(nearest, "out_of_reach");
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
        List<ItemEntity> left = a.level().getEntitiesOfClass(ItemEntity.class, area,
                e -> e.isAlive() && (filter == null || filter.test(e.getItem())));
        if (!left.isEmpty()) {
            o.addProperty("items_left_behind", left.size());
            com.google.gson.JsonArray which = new com.google.gson.JsonArray();
            for (ItemEntity e : left) {
                if (which.size() >= 5) break;
                JsonObject d = dev.allay.bridge.Json.obj("item", dev.allay.api.Ser.id(e.getItem()), "count", e.getItem().getCount(),
                        "pos", dev.allay.api.Ser.vec(e.position()));
                String why = noRoom.contains(e.getId()) ? "inventory_full" : skipped.get(e.getId());
                if (why != null) d.addProperty("why", why);
                which.add(d);
            }
            o.add("items_left", which);
            o.addProperty("note", timedOut
                    ? "ran out of time before picking up everything; action_collect_items picks up the rest"
                    : "some drops could not be picked up (items_left says where and why): dig or bridge to them, or leave them");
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
    public boolean interruptible() {
        return true;
    }

    @Override
    public void onPause() {
        a.stopMoving();
    }

    @Override
    public void onStop() {
        a.stopMoving();
    }
}

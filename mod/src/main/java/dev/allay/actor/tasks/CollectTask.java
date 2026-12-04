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
    private final java.util.Set<Integer> unreachable = new java.util.HashSet<>();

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
        if (start < 0) start = tick;
        if (!a.canMove() || tick - start > maxTicks) return finish();
        List<ItemEntity> items = a.level().getEntitiesOfClass(ItemEntity.class, new AABB(center, center).inflate(radius),
                e -> e.isAlive() && !unreachable.contains(e.getId()));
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
        int left = a.level().getEntitiesOfClass(ItemEntity.class, new AABB(center, center).inflate(radius), ItemEntity::isAlive).size();
        if (left > 0) {
            o.addProperty("items_left_behind", left);
            o.addProperty("note", "some drops could not be reached (walled in or out of reach); see world_entities");
        }
        return o;
    }

    @Override
    public void onStop() {
        a.stopMoving();
    }
}

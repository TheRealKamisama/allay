package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.TaskRunner;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.jetbrains.annotations.Nullable;

/** Approaches an entity and attacks it on full attack cooldown, up to {@code maxHits} or until it dies. */
public final class AttackTask implements TaskRunner.Task {
    private final Actor a;
    private final int entityId;
    private final int maxHits;
    private final boolean approach;
    private @Nullable MoveTask move;
    private int hits;
    private int lastPlan = -100;

    public AttackTask(Actor a, int entityId, int maxHits, boolean approach) {
        this.a = a;
        this.entityId = entityId;
        this.maxHits = maxHits;
        this.approach = approach;
    }

    @Override
    public String name() {
        return "attack";
    }

    @Override
    public @Nullable Object tick(int tick) {
        Player p = a.player();
        Entity e = a.level().getEntity(entityId);
        if (e == null || !e.isAlive()) return result(e, true);
        double reach = p.entityInteractionRange() - 0.3;
        if (!p.canInteractWithEntity(e, -0.3)) {
            if (!approach) throw RpcException.failed("out_of_reach", "target is out of reach");
            if (move == null || tick - lastPlan > 20) {
                move = MoveTask.near(a, e.blockPosition(), Math.max(1.5, reach - 1), true).chase();
                lastPlan = tick;
            }
            try {
                move.tick(tick);
            } catch (RpcException ex) {
                move = null;
            }
            return null;
        }
        a.stopMoving();
        a.lookAt(e.getBoundingBox().getCenter());
        if (p.getAttackStrengthScale(0.5f) < 0.95f) return null;
        a.attack(e);
        hits++;
        if (hits >= maxHits) return result(e, !e.isAlive());
        return null;
    }

    private JsonObject result(@Nullable Entity e, boolean dead) {
        a.stopMoving();
        JsonObject o = new JsonObject();
        o.addProperty("hits", hits);
        o.addProperty("target_dead", dead || e == null || !e.isAlive());
        if (e instanceof LivingEntity le && le.isAlive()) o.addProperty("target_health", Ser.round(le.getHealth()));
        return o;
    }

    @Override
    public void onStop() {
        a.stopMoving();
    }
}

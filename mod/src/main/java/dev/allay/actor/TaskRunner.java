package dev.allay.actor;

import dev.allay.bridge.RpcException;
import java.util.concurrent.CompletableFuture;
import org.jetbrains.annotations.Nullable;

/**
 * Runs at most one {@link Task} per actor, one step per game tick. Starting a new task cancels the previous
 * one (an agent changing its mind should not leave a bot walking somewhere).
 */
public final class TaskRunner {
    private final java.util.function.Supplier<net.minecraft.world.entity.player.@Nullable Player> player;

    /** @param player the actor's player, for the low-air guard (may return null) */
    public TaskRunner(java.util.function.Supplier<net.minecraft.world.entity.player.@Nullable Player> player) {
        this.player = player;
    }

    /** Receives (event type, data) when a task ends, so agents polling events learn about it. */
    private volatile java.util.function.@Nullable BiConsumer<String, com.google.gson.JsonObject> listener;
    private @Nullable Task current;
    private @Nullable CompletableFuture<Object> future;
    private int ticks;
    private int timeoutTicks;

    /** Must be called on the owning game thread. */
    public CompletableFuture<Object> start(Task task, double timeoutSeconds) {
        cancelTask("replaced by " + task.name());
        // Work that can be interrupted waits for the guard to finish; anything else takes over from it.
        if (!task.interruptible()) endReflex();
        stopRequested = false;
        CompletableFuture<Object> f = new CompletableFuture<>();
        current = task;
        future = f;
        ticks = 0;
        timeoutTicks = (int) Math.max(20, timeoutSeconds * 20);
        f.whenComplete((v, e) -> {
            // Cancelled from outside (rpc.cancel, disconnect): stop on the next tick.
            if (f.isCancelled() && future == f) stopRequested = true;
        });
        return f;
    }

    private volatile boolean stopRequested;

    public void setListener(java.util.function.@Nullable BiConsumer<String, com.google.gson.JsonObject> l) {
        this.listener = l;
    }

    private void emit(Task t, @Nullable RpcException error) {
        var l = listener;
        if (l == null) return;
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("task", t.name());
        o.addProperty("ok", error == null);
        if (error != null) {
            o.addProperty("error", error.getMessage());
            o.addProperty("code", error.code());
        }
        o.addProperty("ticks", ticks);
        try {
            l.accept("task_done", o);
        } catch (RuntimeException ignored) {
            // never let event delivery break the game tick
        }
    }

    /**
     * Mining or using things with the head under water is slow and the agent is not watching the air bar: stop any
     * task but a move (which may be the way up) before the player starts drowning.
     */
    private void lowAirGuard(Task t) {
        if (t instanceof dev.allay.actor.tasks.MoveTask) return;
        var p = player.get();
        if (p == null || !p.isUnderWater() || p.getAirSupply() > p.getMaxAirSupply() / 4) return;
        com.google.gson.JsonObject data = dev.allay.bridge.Json.obj("reason", "low_air", "air", p.getAirSupply() + "/" + p.getMaxAirSupply());
        throw new RpcException(RpcException.ACTION_FAILED, t.name() + " stopped: out of air under water. Move to a spot "
                + "above the surface (action_move_to), then retry from there; progress: " + t.progress(), data);
    }

    /** A dead player can do nothing until it respawns; without this, tasks fail with whatever puzzles them first. */
    private void deadGuard(Task t) {
        var p = player.get();
        if (p == null || !p.isDeadOrDying()) return;
        throw RpcException.failed("dead", "you are dead, so " + t.name() + " cannot run: respawn first (on a client, screen_get shows the "
                + "Respawn button; a bot respawns by itself after a second)");
    }

    public @Nullable Task current() {
        return current;
    }

    // ---- reflex ---------------------------------------------------------------------------------------------------

    /** Acts on its own when something happens that cannot wait for the agent; see {@link #setReflex}. */
    public interface Reflex {
        /** Every tick, whatever runs. */
        default void everyTick() {}

        /**
         * A task to run right now, or null. While it runs, {@code current} is paused; it is only offered tasks that are
         * {@link Task#interruptible}.
         */
        @Nullable
        Task engage(@Nullable Task current);
    }

    private @Nullable Reflex reflex;
    private @Nullable Task reflexTask;
    private int reflexTicks;

    public void setReflex(@Nullable Reflex r) {
        reflex = r;
    }

    public boolean hasReflex() {
        return reflex != null;
    }

    public @Nullable Task reflexTask() {
        return reflexTask;
    }

    /** Whether anything moves the actor right now: the agent's task or a reflex. */
    public boolean busy() {
        return current != null || reflexTask != null;
    }

    /** One tick of the reflex. True while it has the actor, so that the agent's task waits. */
    private boolean tickReflex() {
        Reflex r = reflex;
        if (r == null || player.get() == null) return false;
        try {
            r.everyTick();
            if (reflexTask == null) {
                if (current != null && !current.interruptible()) return false;
                reflexTask = r.engage(current);
                if (reflexTask == null) return false;
                reflexTicks = 0;
                if (current != null) current.onPause();
            }
            Object result = reflexTask.tick(++reflexTicks);
            if (result == null) return true;
            endReflex();
            var l = listener;
            if (l != null && result instanceof com.google.gson.JsonObject o) l.accept("guard_done", o.deepCopy());
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger("allaymcp/actor").warn("the guard failed", e);
            endReflex();
        }
        return true;
    }

    private void endReflex() {
        Task t = reflexTask;
        reflexTask = null;
        if (t != null) t.onStop();
    }

    /** Called once per tick by the owning side. */
    public void tick() {
        if (tickReflex()) return;
        Task t = current;
        CompletableFuture<Object> f = future;
        if (t == null || f == null) return;
        if (stopRequested || f.isDone()) {
            finish(null);
            t.onStop();
            stopRequested = false;
            return;
        }
        if (++ticks > timeoutTicks) {
            RpcException e = new RpcException(RpcException.TIMEOUT, t.name() + " timed out after " + ticks / 20 + "s; progress: " + t.progress());
            finish(e);
            t.onStop();
            emit(t, e);
            return;
        }
        try {
            if (!t.guardsItself()) {
                deadGuard(t);
                lowAirGuard(t);
            }
            Object result = t.tick(ticks);
            if (result != null) {
                finish(null);
                t.onStop();
                f.complete(result);
                emit(t, null);
            }
        } catch (RpcException e) {
            finish(e);
            t.onStop();
            emit(t, e);
        } catch (Throwable e) {
            RpcException err = new RpcException(RpcException.INTERNAL, t.name() + " crashed: " + e);
            finish(err);
            t.onStop();
            emit(t, err);
        }
    }

    /** Stops the running task; its pending call fails with CANCELLED. */
    public boolean cancel(String why) {
        boolean reflexing = reflexTask != null;
        endReflex();
        return cancelTask(why) || reflexing;
    }

    private boolean cancelTask(String why) {
        Task t = current;
        if (t == null) return false;
        finish(new RpcException(RpcException.CANCELLED, t.name() + " cancelled: " + why));
        t.onStop();
        return true;
    }

    private void finish(@Nullable RpcException error) {
        CompletableFuture<Object> f = future;
        current = null;
        future = null;
        if (f != null && error != null && !f.isDone()) f.completeExceptionally(error);
    }

    /** One long-running action. {@link #tick} returns non-null (the JSON result) when done, or throws. */
    public interface Task {
        String name();

        @Nullable
        Object tick(int tick) throws Exception;

        /** Release held keys / stop movement. Called exactly once, whatever the outcome. */
        default void onStop() {}

        /** Whether the guard may pause this task to defend the actor: {@link #tick} is then not called for a while. */
        default boolean interruptible() {
            return false;
        }

        /** The guard takes over: let go of keys and whatever else would go on by itself. */
        default void onPause() {}

        /** Whether it deals with running out of air and dying itself instead of being stopped. */
        default boolean guardsItself() {
            return false;
        }

        /** Human-readable progress for timeout messages. */
        default String progress() {
            return "";
        }
    }
}

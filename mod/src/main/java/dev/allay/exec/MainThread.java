package dev.allay.exec;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Queue of work for the game thread, drained once per tick with a time budget so bursts of bridge requests
 * cannot stall the game. At least one task runs per drain, so progress is guaranteed.
 */
public final class MainThread {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/exec");

    private final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final String name;
    private volatile long budgetNanos;
    private volatile Thread owner;

    public MainThread(String name, long budgetMillis) {
        this.name = name;
        this.budgetNanos = budgetMillis * 1_000_000L;
    }

    public void setBudgetMillis(long ms) {
        this.budgetNanos = Math.max(1, ms) * 1_000_000L;
    }

    /** The submitted task running right now on this thread, if any. */
    private static final ThreadLocal<Running> RUNNING = new ThreadLocal<>();

    private static final class Running {
        final CompletableFuture<Object> future;
        Supplier<?> early;
        volatile boolean done;

        Running(CompletableFuture<Object> future) {
            this.future = future;
        }

        /** Answers with the early reply if the task is still running (so the game loop is running inside it). */
        void replyEarly() {
            if (done || early == null || future.isDone()) return;
            try {
                future.complete(early.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public <T> CompletableFuture<T> submit(Callable<T> work) {
        CompletableFuture<T> f = new CompletableFuture<>();
        queue.add(() -> {
            if (f.isDone()) return; // cancelled while queued
            Running prev = RUNNING.get();
            Running me = new Running((CompletableFuture<Object>) f);
            RUNNING.set(me);
            try {
                f.complete(work.call());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            } finally {
                me.done = true;
                RUNNING.set(prev);
            }
        });
        return f;
    }

    /**
     * Called by a handler that is about to do something that may block the game thread for long (a click that loads a
     * world runs nested game ticks until the world is ready). If the game ticks again before the handler returns, the
     * request is answered at once with {@code reply} instead of timing out; the handler's own result is then dropped.
     * {@code gameLoop} queues onto the game's own task queue: blocking waits that run no ticks (reading world data)
     * still run those tasks, so a check queued there notices them too. It must always queue, never run inline
     * (Minecraft::tell, not Minecraft::execute, which runs at once on the game thread).
     */
    public static void replyEarlyIfBlocked(Supplier<?> reply, @Nullable Executor gameLoop) {
        Running r = RUNNING.get();
        if (r == null) return;
        r.early = reply;
        if (gameLoop != null) gameLoop.execute(r::replyEarly);
    }

    public void execute(Runnable r) {
        queue.add(r);
    }

    /** Call from the owning thread's tick event. */
    public void drain() {
        owner = Thread.currentThread();
        Running blocked = RUNNING.get();
        if (blocked != null) blocked.replyEarly(); // re-entered from inside a running task: the game ticks while it blocks
        long deadline = System.nanoTime() + budgetNanos;
        Runnable r;
        do {
            r = queue.poll();
            if (r == null) return;
            try {
                r.run();
            } catch (Throwable t) {
                LOG.error("[{}] queued task failed", name, t);
            }
        } while (System.nanoTime() < deadline);
    }

    public boolean isOwnerThread() {
        return Thread.currentThread() == owner;
    }

    public int pending() {
        return queue.size();
    }
}

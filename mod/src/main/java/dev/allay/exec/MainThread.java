package dev.allay.exec;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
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

    public <T> CompletableFuture<T> submit(Callable<T> work) {
        CompletableFuture<T> f = new CompletableFuture<>();
        queue.add(() -> {
            if (f.isDone()) return; // cancelled while queued
            try {
                f.complete(work.call());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        return f;
    }

    public void execute(Runnable r) {
        queue.add(r);
    }

    /** Call from the owning thread's tick event. */
    public void drain() {
        owner = Thread.currentThread();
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

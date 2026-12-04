package dev.allay.bridge;

/** Token bucket. Not thread-safe on its own; callers synchronize (Session does). */
public final class RateLimiter {
    private final double capacity;
    private final double refillPerNano;
    private double tokens;
    private long last;

    public RateLimiter(double capacity, double refillPerSecond) {
        this.capacity = capacity;
        this.refillPerNano = refillPerSecond / 1_000_000_000d;
        this.tokens = capacity;
        this.last = System.nanoTime();
    }

    public boolean tryAcquire() {
        return tryAcquire(System.nanoTime());
    }

    boolean tryAcquire(long now) {
        tokens = Math.min(capacity, tokens + (now - last) * refillPerNano);
        last = now;
        if (tokens >= 1) {
            tokens -= 1;
            return true;
        }
        return false;
    }
}

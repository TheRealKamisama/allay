package dev.allay.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jetbrains.annotations.Nullable;

/** One authenticated bridge connection. */
public final class Session {
    /** Where outgoing text goes (a WebSocket channel, or a test sink). */
    public interface Outbound {
        void send(String text);

        boolean isOpen();

        void close();
    }

    private static final AtomicLong IDS = new AtomicLong();

    private final long id = IDS.incrementAndGet();
    private final Principal principal;
    private final Outbound out;
    private volatile Set<Scope> scopes;
    private final RateLimiter readLimiter;
    private final RateLimiter actLimiter;
    private final Map<String, CompletableFuture<?>> inFlight = new ConcurrentHashMap<>();
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();
    private volatile long tick;

    public Session(Principal principal, Outbound out, double readPerSecond, double actPerSecond) {
        this.principal = principal;
        this.out = out;
        this.scopes = expand(principal.scopes());
        this.readLimiter = new RateLimiter(Math.max(10, readPerSecond * 2), readPerSecond);
        this.actLimiter = new RateLimiter(Math.max(5, actPerSecond * 2), actPerSecond);
    }

    public long id() {
        return id;
    }

    public Principal principal() {
        return principal;
    }

    /** Effective scopes (may be narrower than the token's, e.g. when tunnelled through a server). */
    public Set<Scope> scopes() {
        return scopes;
    }

    /** Narrows effective scopes to those both the token and {@code granted} allow (ADMIN expands to all). */
    public void restrictScopes(Set<Scope> granted) {
        EnumSet<Scope> s = expand(principal.scopes());
        s.retainAll(expand(granted));
        this.scopes = s;
    }

    private static EnumSet<Scope> expand(Set<Scope> in) {
        if (in.contains(Scope.ADMIN)) return EnumSet.allOf(Scope.class);
        return in.isEmpty() ? EnumSet.noneOf(Scope.class) : EnumSet.copyOf(in);
    }

    public boolean allows(Scope needed) {
        return Scope.allows(scopes, needed);
    }

    synchronized boolean tryAcquire(Scope scope) {
        return (scope == Scope.READ ? readLimiter : actLimiter).tryAcquire();
    }

    public boolean isOpen() {
        return out.isOpen();
    }

    public void send(String text) {
        if (out.isOpen()) out.send(text);
    }

    public void close() {
        out.close();
    }

    /** Pushes an event notification to this session. */
    public void sendEvent(String type, JsonElement data) {
        JsonObject params = new JsonObject();
        params.addProperty("type", type);
        params.addProperty("tick", tick);
        params.add("data", data);
        JsonObject msg = new JsonObject();
        msg.addProperty("jsonrpc", "2.0");
        msg.addProperty("method", "event");
        msg.add("params", params);
        send(msg.toString());
    }

    public void setTick(long tick) {
        this.tick = tick;
    }

    void track(String requestId, CompletableFuture<?> f) {
        inFlight.put(requestId, f);
        f.whenComplete((r, e) -> inFlight.remove(requestId, f));
    }

    boolean cancel(String requestId) {
        CompletableFuture<?> f = inFlight.get(requestId);
        return f != null && f.cancel(false);
    }

    /** Cancels everything still running (connection closed). */
    public void cancelAll() {
        inFlight.values().forEach(f -> f.cancel(false));
    }

    @SuppressWarnings("unchecked")
    public <T> @Nullable T attr(String key) {
        return (T) attributes.get(key);
    }

    public void setAttr(String key, @Nullable Object value) {
        if (value == null) attributes.remove(key);
        else attributes.put(key, value);
    }
}

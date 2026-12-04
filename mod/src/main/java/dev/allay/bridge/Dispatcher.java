package dev.allay.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Parses JSON-RPC requests, enforces scopes and rate limits, routes to the host, and writes responses.
 * Built-in methods: {@code rpc.hello}, {@code rpc.describe}, {@code rpc.cancel}.
 */
public final class Dispatcher<C> {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/rpc");
    public static final int PROTOCOL = 1;

    /** Implemented by each bridge (client, server): knows the game state and threads. */
    public interface Host<C> {
        String bridgeName();

        JsonObject hello(Session session);

        /** Null when the method can run for this session now, otherwise a short reason. */
        @Nullable
        String unavailable(RpcMethod<C> method, Session session);

        /** The params schema to publish (hosts may add host-specific params such as "actor"). */
        default JsonObject describeParams(RpcMethod<C> method) {
            return method.params();
        }

        /** Runs the method on the right thread and completes with its (possibly async) result. */
        CompletableFuture<Object> invoke(RpcMethod<C> method, Session session, Params params);
    }

    private final RpcRegistry<C> registry;
    private final Host<C> host;
    private final @Nullable AuditLog audit;

    public Dispatcher(RpcRegistry<C> registry, Host<C> host, @Nullable AuditLog audit) {
        this.registry = registry;
        this.host = host;
        this.audit = audit;
    }

    public RpcRegistry<C> registry() {
        return registry;
    }

    /** Entry point for one inbound text frame. Never throws; always answers requests that carry an id. */
    public void handle(Session session, String text) {
        JsonObject req;
        try {
            JsonElement el = JsonParser.parseString(text);
            if (!el.isJsonObject()) {
                session.send(error(JsonNull.INSTANCE, RpcException.INVALID_REQUEST, "batch requests are not supported", null));
                return;
            }
            req = el.getAsJsonObject();
        } catch (JsonSyntaxException | IllegalStateException e) {
            session.send(error(JsonNull.INSTANCE, RpcException.PARSE_ERROR, "parse error", null));
            return;
        }

        JsonElement id = req.has("id") ? req.get("id") : null;
        boolean notification = id == null;
        String method = req.has("method") && req.get("method").isJsonPrimitive() ? req.get("method").getAsString() : null;
        if (method == null) {
            if (!notification) session.send(error(id, RpcException.INVALID_REQUEST, "missing method", null));
            return;
        }
        JsonElement rawParams = req.get("params");
        if (rawParams != null && !rawParams.isJsonNull() && !rawParams.isJsonObject()) {
            if (!notification) session.send(error(id, RpcException.INVALID_PARAMS, "params must be an object", null));
            return;
        }
        Params params = new Params(rawParams != null && rawParams.isJsonObject() ? rawParams.getAsJsonObject() : null);

        CompletableFuture<Object> result;
        RpcMethod<C> m = null;
        try {
            result = switch (method) {
                case "rpc.hello" -> CompletableFuture.completedFuture(host.hello(session));
                case "rpc.describe" -> CompletableFuture.completedFuture(describe(session));
                case "rpc.cancel" -> CompletableFuture.completedFuture(cancel(session, params));
                default -> {
                    m = registry.get(method);
                    if (m == null) throw new RpcException(RpcException.METHOD_NOT_FOUND, "unknown method " + method);
                    yield invoke(m, session, params);
                }
            };
        } catch (RpcException e) {
            result = CompletableFuture.failedFuture(e);
        } catch (RuntimeException e) {
            result = CompletableFuture.failedFuture(e);
        }

        if (!notification) session.track(id.toString(), result);
        final RpcMethod<C> audited = m;
        result.whenComplete((value, err) -> {
            Throwable cause = unwrap(err);
            if (audited != null && audited.scope() != Scope.READ && audit != null) {
                audit.record(host.bridgeName(), session.principal(), audited.name(), params.raw().toString(),
                        cause == null ? "ok" : "error: " + cause.getMessage());
            }
            if (notification) return;
            if (cause == null) {
                JsonObject res = new JsonObject();
                res.addProperty("jsonrpc", "2.0");
                res.add("id", id);
                res.add("result", Json.toTree(value));
                session.send(res.toString());
            } else if (cause instanceof RpcException re) {
                session.send(error(id, re.code(), re.getMessage(), re.data()));
            } else if (cause instanceof CancellationException) {
                session.send(error(id, RpcException.CANCELLED, "cancelled", null));
            } else {
                LOG.error("bridge method {} failed", audited != null ? audited.name() : method, cause);
                session.send(error(id, RpcException.INTERNAL, cause.getClass().getSimpleName() + ": " + cause.getMessage(), null));
            }
        });
    }

    private CompletableFuture<Object> invoke(RpcMethod<C> m, Session session, Params params) {
        if (!session.allows(m.scope())) {
            throw new RpcException(RpcException.FORBIDDEN, m.name() + " needs scope '" + m.scope().id() + "'");
        }
        validate(host.describeParams(m), m, params);
        String why = host.unavailable(m, session);
        if (why != null) throw RpcException.unavailable(m.name() + " is unavailable: " + why);
        if (!session.tryAcquire(m.scope())) {
            throw new RpcException(RpcException.RATE_LIMITED, "rate limited; slow down");
        }
        CompletableFuture<Object> outer = new CompletableFuture<>();
        link(host.invoke(m, session, params), outer);
        return outer;
    }

    /**
     * Rejects missing required and unknown parameters with a message that lists the valid ones. Agents guess
     * parameter names; silently ignoring a misspelt filter turns "find X" into "find everything".
     */
    static void validate(JsonObject schema, RpcMethod<?> m, Params params) {
        JsonObject props = schema.has("properties") ? schema.getAsJsonObject("properties") : new JsonObject();
        if (schema.has("additionalProperties") && !schema.get("additionalProperties").isJsonPrimitive()) return;
        if (schema.has("additionalProperties") && schema.get("additionalProperties").getAsBoolean()) return;
        java.util.List<String> unknown = new java.util.ArrayList<>();
        for (String k : params.raw().keySet()) {
            if (props.has(k) || k.equals("actor") || (k.equals("timeout_s") && m.isLong())) continue;
            unknown.add(k);
        }
        java.util.List<String> missing = new java.util.ArrayList<>();
        if (schema.has("required")) {
            for (JsonElement r : schema.getAsJsonArray("required")) {
                JsonElement v = params.raw().get(r.getAsString());
                if (v == null || v.isJsonNull()) missing.add(r.getAsString());
            }
        }
        if (unknown.isEmpty() && missing.isEmpty()) return;
        StringBuilder msg = new StringBuilder(m.name()).append(':');
        if (!missing.isEmpty()) msg.append(" missing required ").append(String.join(", ", missing)).append(';');
        if (!unknown.isEmpty()) msg.append(" unknown parameter").append(unknown.size() > 1 ? "s " : " ").append(String.join(", ", unknown)).append(';');
        msg.append(" valid parameters: ").append(props.keySet().isEmpty() ? "(none)" : String.join(", ", props.keySet()));
        JsonObject data = new JsonObject();
        if (!missing.isEmpty()) data.add("missing", Json.strings(missing));
        if (!unknown.isEmpty()) data.add("unknown", Json.strings(unknown));
        throw new RpcException(RpcException.INVALID_PARAMS, msg.toString(), data);
    }

    /**
     * Completes {@code outer} with the eventual value of {@code source}, unwrapping nested futures returned by
     * long-running handlers. Cancelling {@code outer} (rpc.cancel, disconnect) cancels the inner task too.
     */
    static void link(CompletableFuture<?> source, CompletableFuture<Object> outer) {
        outer.whenComplete((v, e) -> {
            if (outer.isCancelled()) source.cancel(false);
        });
        source.whenComplete((v, e) -> {
            if (e != null) outer.completeExceptionally(unwrap(e));
            else if (v instanceof CompletableFuture<?> inner) link(inner, outer);
            else outer.complete(v);
        });
    }

    private JsonObject describe(Session session) {
        JsonArray arr = new JsonArray();
        for (RpcMethod<C> m : registry.all()) {
            JsonObject o = new JsonObject();
            o.addProperty("name", m.name());
            o.addProperty("description", m.description());
            o.addProperty("scope", m.scope().id());
            o.add("params", host.describeParams(m));
            o.addProperty("long", m.isLong());
            String why = !session.allows(m.scope()) ? "needs scope '" + m.scope().id() + "'" : host.unavailable(m, session);
            o.addProperty("allowed", why == null);
            if (why != null) o.addProperty("unavailable", why);
            arr.add(o);
        }
        JsonObject res = new JsonObject();
        res.add("methods", arr);
        return res;
    }

    private JsonObject cancel(Session session, Params params) {
        JsonElement target = params.raw().get("id");
        if (target == null) throw RpcException.invalidParams("missing 'id'");
        JsonObject res = new JsonObject();
        res.addProperty("cancelled", session.cancel(target.toString()));
        return res;
    }

    static Throwable unwrap(@Nullable Throwable t) {
        while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    static String error(JsonElement id, int code, String message, @Nullable JsonElement data) {
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message == null ? "error" : message);
        if (data != null) err.add("data", data);
        JsonObject res = new JsonObject();
        res.addProperty("jsonrpc", "2.0");
        res.add("id", id == null ? JsonNull.INSTANCE : id);
        res.add("error", err);
        return res.toString();
    }

    static JsonPrimitive prim(String s) {
        return new JsonPrimitive(s);
    }
}

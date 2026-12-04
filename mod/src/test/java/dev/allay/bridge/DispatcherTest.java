package dev.allay.bridge;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DispatcherTest {
    private final RpcRegistry<Params> registry = new RpcRegistry<>();
    private final TestHost host = new TestHost();
    private final Dispatcher<Params> dispatcher = new Dispatcher<>(registry, host, null);
    private final CompletableFuture<Object> longTask = new CompletableFuture<>();

    @BeforeEach
    void setUp() {
        registry.register(RpcMethod.<Params>builder("math.add")
                .params(Schema.object().req("a", Schema.integer(), "a").req("b", Schema.integer(), "b"))
                .handler(p -> p.integer("a") + p.integer("b")));
        registry.register(RpcMethod.<Params>builder("act.jump").scope(Scope.ACT).handler(p -> "jumped"));
        registry.register(RpcMethod.<Params>builder("x.unavailable").handler(p -> "never"));
        registry.register(RpcMethod.<Params>builder("x.fail").handler(p -> {
            throw RpcException.failed("out_of_reach", "too far");
        }));
        registry.register(RpcMethod.<Params>builder("x.long").isLong().handler(p -> longTask));
    }

    private CapturingOutbound out;

    private Session session(Scope... scopes) {
        out = new CapturingOutbound();
        return new Session(new Principal("t", scopes.length == 0 ? Set.of() : EnumSet.of(scopes[0], scopes)), out, 1000, 1000);
    }

    @Test
    void callsMethodAndReturnsResult() {
        Session s = session(Scope.READ);
        dispatcher.handle(s, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"math.add\",\"params\":{\"a\":2,\"b\":3}}");
        JsonObject res = out.last();
        assertEquals(1, res.get("id").getAsInt());
        assertEquals(5, res.get("result").getAsInt());
    }

    @Test
    void invalidParamsAndUnknownMethod() {
        Session s = session(Scope.READ);
        dispatcher.handle(s, "{\"id\":2,\"method\":\"math.add\",\"params\":{\"a\":\"x\",\"b\":1}}");
        assertEquals(RpcException.INVALID_PARAMS, out.last().getAsJsonObject("error").get("code").getAsInt());
        dispatcher.handle(s, "{\"id\":3,\"method\":\"nope\"}");
        assertEquals(RpcException.METHOD_NOT_FOUND, out.last().getAsJsonObject("error").get("code").getAsInt());
        dispatcher.handle(s, "not json");
        assertEquals(RpcException.PARSE_ERROR, out.last().getAsJsonObject("error").get("code").getAsInt());
        dispatcher.handle(s, "[1,2]");
        assertEquals(RpcException.INVALID_REQUEST, out.last().getAsJsonObject("error").get("code").getAsInt());
    }

    @Test
    void enforcesScopes() {
        Session s = session(Scope.READ);
        dispatcher.handle(s, "{\"id\":4,\"method\":\"act.jump\"}");
        assertEquals(RpcException.FORBIDDEN, out.last().getAsJsonObject("error").get("code").getAsInt());
        Session admin = session(Scope.ADMIN);
        dispatcher.handle(admin, "{\"id\":5,\"method\":\"act.jump\"}");
        assertEquals("jumped", out.last().get("result").getAsString());
    }

    @Test
    void reportsUnavailableAndActionFailures() {
        Session s = session(Scope.READ);
        dispatcher.handle(s, "{\"id\":6,\"method\":\"x.unavailable\"}");
        assertEquals(RpcException.UNAVAILABLE, out.last().getAsJsonObject("error").get("code").getAsInt());
        dispatcher.handle(s, "{\"id\":7,\"method\":\"x.fail\"}");
        JsonObject err = out.last().getAsJsonObject("error");
        assertEquals(RpcException.ACTION_FAILED, err.get("code").getAsInt());
        assertEquals("out_of_reach", err.getAsJsonObject("data").get("reason").getAsString());
    }

    @Test
    void describeMarksAllowedMethods() {
        Session s = session(Scope.READ);
        dispatcher.handle(s, "{\"id\":8,\"method\":\"rpc.describe\"}");
        var methods = out.last().getAsJsonObject("result").getAsJsonArray("methods");
        assertEquals(5, methods.size());
        for (var m : methods) {
            JsonObject o = m.getAsJsonObject();
            boolean allowed = o.get("allowed").getAsBoolean();
            switch (o.get("name").getAsString()) {
                case "math.add" -> assertTrue(allowed);
                case "act.jump" -> assertFalse(allowed);
                case "x.unavailable" -> assertEquals("no world", o.get("unavailable").getAsString());
                case "x.long" -> assertTrue(o.get("long").getAsBoolean());
                default -> {}
            }
        }
    }

    @Test
    void longTasksResolveLaterAndCanBeCancelled() {
        Session s = session(Scope.READ);
        dispatcher.handle(s, "{\"id\":9,\"method\":\"x.long\"}");
        assertTrue(out.sent.isEmpty(), "no response until the task completes");
        dispatcher.handle(s, "{\"id\":10,\"method\":\"rpc.cancel\",\"params\":{\"id\":9}}");
        // Both the cancel ack and the cancelled call's error arrive.
        assertTrue(out.sent.stream().anyMatch(t -> t.contains("\"id\":9") && t.contains(String.valueOf(RpcException.CANCELLED))));
        assertTrue(longTask.isCancelled(), "inner task is cancelled too");
    }

    @Test
    void notificationsGetNoResponse() {
        Session s = session(Scope.READ);
        dispatcher.handle(s, "{\"method\":\"math.add\",\"params\":{\"a\":1,\"b\":1}}");
        assertTrue(out.sent.isEmpty());
    }

    @Test
    void rateLimitsActions() {
        out = new CapturingOutbound();
        Session s = new Session(new Principal("t", EnumSet.of(Scope.ACT)), out, 1, 1);
        int limited = 0;
        for (int i = 0; i < 20; i++) {
            dispatcher.handle(s, "{\"id\":" + (100 + i) + ",\"method\":\"act.jump\"}");
            if (out.last().has("error") && out.last().getAsJsonObject("error").get("code").getAsInt() == RpcException.RATE_LIMITED) limited++;
        }
        assertTrue(limited > 10, "most of a burst of 20 is limited, got " + limited);
    }
}

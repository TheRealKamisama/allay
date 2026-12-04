package dev.allay.bridge;

import com.google.gson.JsonObject;
import java.util.concurrent.CompletableFuture;
import org.jetbrains.annotations.Nullable;

/** Minimal Dispatcher host: runs handlers inline with the Params as context. */
final class TestHost implements Dispatcher.Host<Params> {
    @Nullable String unavailableReason;

    @Override
    public String bridgeName() {
        return "test";
    }

    @Override
    public JsonObject hello(Session session) {
        return Json.obj("protocol", Dispatcher.PROTOCOL, "side", "test", "scopes", Json.strings(session.scopes().stream().map(Scope::id).toList()));
    }

    @Override
    public @Nullable String unavailable(RpcMethod<Params> method, Session session) {
        return method.name().equals("x.unavailable") ? "no world" : unavailableReason;
    }

    @Override
    public CompletableFuture<Object> invoke(RpcMethod<Params> method, Session session, Params params) {
        try {
            return CompletableFuture.completedFuture(method.handler().handle(params));
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}

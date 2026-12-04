package dev.allay.client;

import dev.allay.api.Ctx;
import dev.allay.bridge.Params;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.Session;
import java.util.concurrent.CompletableFuture;

/** Client side of the client→server tunnel over optional payloads. Implemented in the server-mode phase. */
public final class Tunnel {
    private Tunnel() {}

    public static boolean serverHasAllay() {
        return false;
    }

    public static CompletableFuture<Object> forward(RpcMethod<Ctx> m, Session s, Params p) {
        return CompletableFuture.failedFuture(RpcException.unavailable("tunnel not available"));
    }
}

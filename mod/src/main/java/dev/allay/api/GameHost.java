package dev.allay.api;

import dev.allay.bridge.Dispatcher;
import dev.allay.bridge.Params;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.Session;
import java.util.concurrent.CompletableFuture;

/** Common Host plumbing: run NONE methods inline, everything else through the side's main-thread queue. */
public abstract class GameHost implements Dispatcher.Host<Ctx> {
    @Override
    public CompletableFuture<Object> invoke(RpcMethod<Ctx> m, Session s, Params p) {
        if (m.need() == RpcMethod.Need.NONE) {
            try {
                return CompletableFuture.completedFuture(m.handler().handle(new Ctx(s, p, null, () -> null, null)));
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        }
        return route(m, s, p);
    }

    /** Schedule on the right game thread, build the Ctx there, and run the handler. */
    protected abstract CompletableFuture<Object> route(RpcMethod<Ctx> m, Session s, Params p);
}

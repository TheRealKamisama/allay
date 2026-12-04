package dev.allay.bridge;

import com.google.gson.JsonObject;

/**
 * Metadata and implementation of one bridge method.
 *
 * @param <C> the context type handed to handlers (supplied by the bridge host)
 */
public record RpcMethod<C>(
        String name,
        String description,
        Scope scope,
        Need need,
        JsonObject params,
        boolean isLong,
        boolean usesActor,
        Handler<C> handler) {

    /** Where a method can run. Hosts use this to decide availability and routing. */
    public enum Need {
        /** Runs against whatever world view the host has (client level or server level). */
        ANY,
        /** Needs the game client (screens, key bindings, client-only rendering data). */
        CLIENT,
        /** Needs authoritative server data (ServerLevel, block entity NBT, capabilities, bots). */
        SERVER,
        /** Runs without touching the game (session plumbing). Executed off the main thread. */
        NONE
    }

    @FunctionalInterface
    public interface Handler<C> {
        /**
         * Runs on the host's main thread (unless need == NONE). May return a JsonElement, a primitive, a String,
         * null, or a {@link java.util.concurrent.CompletableFuture} of any of those for long-running work.
         */
        Object handle(C ctx) throws Exception;
    }

    public static <C> Builder<C> builder(String name) {
        return new Builder<>(name);
    }

    public static final class Builder<C> {
        private final String name;
        private String description = "";
        private Scope scope = Scope.READ;
        private Need need = Need.ANY;
        private JsonObject params = Schema.empty();
        private boolean isLong;
        private boolean usesActor;

        private Builder(String name) {
            this.name = name;
        }

        public Builder<C> desc(String description) {
            this.description = description;
            return this;
        }

        public Builder<C> scope(Scope scope) {
            this.scope = scope;
            return this;
        }

        public Builder<C> need(Need need) {
            this.need = need;
            return this;
        }

        public Builder<C> params(Schema schema) {
            this.params = schema.build();
            return this;
        }

        public Builder<C> params(JsonObject schema) {
            this.params = schema;
            return this;
        }

        /** Long-running: may return a future that completes many ticks later. */
        public Builder<C> isLong() {
            this.isLong = true;
            return this;
        }

        /** Acts on behalf of an actor (the local player, a tunnelled player or a bot). */
        public Builder<C> actor() {
            this.usesActor = true;
            return this;
        }

        public RpcMethod<C> handler(Handler<C> handler) {
            return new RpcMethod<>(name, description, scope, need, params, isLong, usesActor, handler);
        }
    }
}

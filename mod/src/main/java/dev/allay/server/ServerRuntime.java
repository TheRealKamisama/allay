package dev.allay.server;

import dev.allay.api.Ctx;
import dev.allay.bridge.Params;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.Session;
import dev.allay.config.AllayConfig;
import dev.allay.exec.MainThread;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

/**
 * Per-server state shared by the server bridge, the tunnel and singleplayer routing: the server-thread work
 * queue and one {@link ServerPlayerActor} per controlled player.
 */
public final class ServerRuntime {
    private static volatile @Nullable ServerRuntime current;

    private final MinecraftServer server;
    private final MainThread main = new MainThread("server", 8);
    private final Map<UUID, ServerPlayerActor> actors = new ConcurrentHashMap<>();

    private ServerRuntime(MinecraftServer server) {
        this.server = server;
    }

    public static @Nullable ServerRuntime get() {
        return current;
    }

    static ServerRuntime start(MinecraftServer server) {
        ServerRuntime rt = new ServerRuntime(server);
        current = rt;
        return rt;
    }

    static void stop() {
        ServerRuntime rt = current;
        current = null;
        if (rt != null) rt.actors.values().forEach(a -> a.tasks().cancel("server stopping"));
    }

    public MinecraftServer server() {
        return server;
    }

    public MainThread main() {
        return main;
    }

    /** Called every server tick (post). */
    void tick() {
        main.setBudgetMillis(AllayConfig.TICK_BUDGET_MS.get());
        main.drain();
        for (ServerPlayerActor a : actors.values()) {
            // Respawning replaces the player object: follow it.
            ServerPlayer now = server.getPlayerList().getPlayer(a.player().getUUID());
            if (now != null && now != a.player()) a.rebind(now);
        }
        actors.values().removeIf(a -> a.player().isRemoved() && server.getPlayerList().getPlayer(a.player().getUUID()) == null);
        for (ServerPlayerActor a : actors.values()) a.tasks().tick();
    }

    public ServerPlayerActor actorFor(ServerPlayer p) {
        return actors.computeIfAbsent(p.getUUID(), id -> new ServerPlayerActor(p));
    }

    public void registerActor(ServerPlayerActor a) {
        actors.put(a.player().getUUID(), a);
    }

    public void removeActor(UUID id) {
        ServerPlayerActor a = actors.remove(id);
        if (a != null) a.tasks().cancel("actor removed");
    }

    public Map<UUID, ServerPlayerActor> actors() {
        return actors;
    }

    /**
     * Runs a method on the server thread with a server-side Ctx.
     *
     * @param actorSupplier resolves the actor on the server thread (may return null)
     */
    public CompletableFuture<Object> run(RpcMethod<Ctx> m, Session s, Params p, Supplier<@Nullable ServerPlayerActor> actorSupplier) {
        return main.submit(() -> {
            ServerPlayerActor actor = actorSupplier.get();
            ServerLevel level = actor != null ? actor.player().serverLevel() : server.overworld();
            if (p.has("dimension")) level = dimension(p.str("dimension"));
            Ctx ctx = new Ctx(s, p, level, () -> actor, server);
            return m.handler().handle(ctx);
        });
    }

    private ServerLevel dimension(String id) {
        for (ServerLevel l : server.getAllLevels()) {
            if (l.dimension().location().toString().equals(id)) return l;
        }
        throw RpcException.invalidParams("unknown dimension " + id);
    }
}

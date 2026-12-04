package dev.allay.api;

import dev.allay.actor.Actor;
import dev.allay.bridge.Params;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.Session;
import java.util.function.Supplier;
import net.minecraft.core.HolderLookup;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/** Everything a method handler needs. Built by the bridge host on the game thread for each call. */
public final class Ctx {
    private final Session session;
    private final Params params;
    private final @Nullable Level level;
    private final Supplier<@Nullable Actor> actor;
    private final @Nullable MinecraftServer server;

    public Ctx(Session session, Params params, @Nullable Level level, Supplier<@Nullable Actor> actor, @Nullable MinecraftServer server) {
        this.session = session;
        this.params = params;
        this.level = level;
        this.actor = actor;
        this.server = server;
    }

    public Session session() {
        return session;
    }

    public Params p() {
        return params;
    }

    public Level level() {
        if (level == null) throw RpcException.unavailable("no world loaded (join a world first)");
        return level;
    }

    public boolean hasLevel() {
        return level != null;
    }

    public boolean isServerSide() {
        return level != null ? !level.isClientSide() : server != null;
    }

    public ServerLevel serverLevel() {
        if (level() instanceof ServerLevel sl) return sl;
        throw RpcException.unavailable("this method needs server-side data (install Allay on the server, or use singleplayer)");
    }

    public MinecraftServer server() {
        if (server == null) throw RpcException.unavailable("no server available");
        return server;
    }

    public Actor actor() {
        Actor a = actor.get();
        if (a == null) {
            throw RpcException.unavailable(isServerSide()
                    ? "no actor: spawn a bot with bot_spawn, or pass 'actor' with a bot/player name"
                    : "no player (join a world first)");
        }
        return a;
    }

    public @Nullable Actor actorOrNull() {
        return actor.get();
    }

    public HolderLookup.Provider registries() {
        return level().registryAccess();
    }
}

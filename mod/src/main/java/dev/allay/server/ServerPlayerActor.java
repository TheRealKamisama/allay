package dev.allay.server;

import dev.allay.actor.Actor;
import dev.allay.actor.TaskRunner;
import net.minecraft.server.level.ServerPlayer;

/** Actor backed by a server-side player: a bot, or a real player acting through the tunnel/singleplayer. */
public class ServerPlayerActor implements Actor {
    protected final ServerPlayer player;
    private final TaskRunner tasks = new TaskRunner();

    public ServerPlayerActor(ServerPlayer player) {
        this.player = player;
    }

    @Override
    public String name() {
        return player.getGameProfile().getName();
    }

    @Override
    public ServerPlayer player() {
        return player;
    }

    @Override
    public boolean isClientSide() {
        return false;
    }

    @Override
    public TaskRunner tasks() {
        return tasks;
    }

    /** Whether this actor is an Allay bot (as opposed to a real connected player). */
    public boolean isBot() {
        return false;
    }
}

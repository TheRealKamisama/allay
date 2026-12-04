package dev.allay.client;

import dev.allay.actor.Actor;
import dev.allay.actor.TaskRunner;
import dev.allay.bridge.RpcException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

/**
 * The local player. The LocalPlayer object is replaced on respawn and dimension change, so it is looked up on
 * every use; the task runner survives those swaps.
 */
public final class ClientActor implements Actor {
    public static final ClientActor INSTANCE = new ClientActor();
    private final TaskRunner tasks = new TaskRunner();

    private ClientActor() {}

    @Override
    public String name() {
        return player().getGameProfile().getName();
    }

    @Override
    public LocalPlayer player() {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) throw RpcException.unavailable("no player (join a world first)");
        return p;
    }

    public boolean present() {
        return Minecraft.getInstance().player != null;
    }

    @Override
    public boolean isClientSide() {
        return true;
    }

    @Override
    public TaskRunner tasks() {
        return tasks;
    }
}

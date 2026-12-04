package dev.allay.server;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Server lifecycle hooks (registered on the NeoForge event bus for both dedicated and integrated servers). */
public final class ServerEvents {
    @SubscribeEvent
    public void onStarted(ServerStartedEvent e) {
        ServerRuntime rt = ServerRuntime.start(e.getServer());
        ServerBridge.start(e.getServer(), rt);
    }

    @SubscribeEvent
    public void onStopping(ServerStoppingEvent e) {
        ServerBridge.stop();
        ServerRuntime.stop();
    }

    @SubscribeEvent
    public void onTick(ServerTickEvent.Post e) {
        ServerRuntime rt = ServerRuntime.get();
        if (rt != null) rt.tick();
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent e) {
        if (e.getEntity() instanceof net.minecraft.server.level.ServerPlayer p) ServerTunnel.onLogout(p);
    }
}

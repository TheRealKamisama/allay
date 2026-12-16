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

    private static void broadcast(String type, com.google.gson.JsonObject data) {
        ServerBridge b = ServerBridge.get();
        if (b != null) b.broadcast(type, data);
    }

    @SubscribeEvent
    public void onChat(net.neoforged.neoforge.event.ServerChatEvent e) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("from", e.getUsername());
        o.addProperty("text", e.getRawText());
        o.addProperty("untrusted", true);
        broadcast("chat", o);
    }

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent e) {
        if (e.getEntity() instanceof dev.allay.server.bot.AllayBot) return;
        broadcast("player_join", dev.allay.bridge.Json.obj("name", e.getEntity().getGameProfile().getName()));
    }

    @SubscribeEvent
    public void onLogoutEvent(PlayerEvent.PlayerLoggedOutEvent e) {
        if (e.getEntity() instanceof dev.allay.server.bot.AllayBot) return;
        broadcast("player_leave", dev.allay.bridge.Json.obj("name", e.getEntity().getGameProfile().getName()));
    }

    @SubscribeEvent
    public void onBotDamage(net.neoforged.neoforge.event.entity.living.LivingDamageEvent.Post e) {
        if (!(e.getEntity() instanceof dev.allay.server.bot.AllayBot bot)) return;
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("actor", bot.getGameProfile().getName());
        o.addProperty("amount", dev.allay.api.Ser.round(e.getNewDamage()));
        o.addProperty("health", dev.allay.api.Ser.round(bot.getHealth()));
        o.addProperty("max_health", dev.allay.api.Ser.round(bot.getMaxHealth()));
        o.addProperty("source", e.getSource().getMsgId());
        if (e.getSource().getEntity() != null) o.addProperty("attacker", e.getSource().getEntity() instanceof net.minecraft.world.entity.player.Player pl ? "player " + pl.getGameProfile().getName()
                : net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getSource().getEntity().getType()).toString());
        broadcast("bot_damage", o);
    }

    @SubscribeEvent
    public void onBotDeath(net.neoforged.neoforge.event.entity.living.LivingDeathEvent e) {
        if (!(e.getEntity() instanceof dev.allay.server.bot.AllayBot bot)) return;
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("actor", bot.getGameProfile().getName());
        o.addProperty("message", e.getSource().getLocalizedDeathMessage(bot).getString());
        o.add("pos", dev.allay.api.Ser.pos(bot.blockPosition()));
        o.addProperty("note", "the bot drops its items and respawns after one second");
        broadcast("bot_death", o);
    }
}

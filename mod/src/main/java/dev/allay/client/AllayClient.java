package dev.allay.client;

import dev.allay.AllayMod;
import dev.allay.api.RecipeIndex;
import dev.allay.bridge.Json;
import dev.allay.config.AllayConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RecipesUpdatedEvent;
import net.neoforged.neoforge.common.NeoForge;

/** Client entry point: only loaded on the physical client. */
@Mod(value = AllayMod.MOD_ID, dist = Dist.CLIENT)
public final class AllayClient {
    private static boolean hintShown;

    public AllayClient(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.CLIENT, AllayConfig.CLIENT_SPEC);
        ClientBridge bridge = ClientBridge.create();
        dev.allay.net.TunnelPayload.clientHandler = Tunnel::receive;
        bridge.registerEvents();
        modBus.addListener(FMLClientSetupEvent.class, e -> e.enqueueWork(bridge::start));
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, e -> bridge.tick());
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingIn.class, e -> {
            bridge.broadcast("world_join", Json.obj("mode", bridge.mode()));
            bridge.broadcast("methods_changed", Json.obj());
            showHint(bridge);
        });
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingOut.class, e -> {
            ClientActor.INSTANCE.tasks().cancel("left the world");
            Tunnel.reset();
            RecipeIndex.invalidate();
            bridge.broadcast("world_leave", Json.obj());
            bridge.broadcast("methods_changed", Json.obj());
        });
        NeoForge.EVENT_BUS.addListener(RecipesUpdatedEvent.class, e -> RecipeIndex.invalidate());
    }

    private static void showHint(ClientBridge bridge) {
        if (hintShown || !AllayConfig.CLIENT_SHOW_TOKEN_HINT.get() || bridge.hasSessions()) return;
        hintShown = true;
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("[Allay] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal("Agent bridge on 127.0.0.1:" + AllayConfig.CLIENT_PORT.get()
                        + ". Token: " + bridge.tokenFile()).withStyle(ChatFormatting.GRAY)));
    }
}

package dev.allay.client;

import dev.allay.api.Ctx;
import dev.allay.api.RegistryApi;
import dev.allay.bridge.RpcRegistry;

/** Client-only method groups (screens, keys, rich tooltips). */
public final class ClientApi {
    private ClientApi() {}

    public static void register(RpcRegistry<Ctx> r) {
        RegistryApi.tooltips = ClientTooltips::lines;
        dev.allay.api.MenuInfo.titleProvider = p -> {
            var screen = net.minecraft.client.Minecraft.getInstance().screen;
            return screen == null ? null : screen.getTitle().getString();
        };
        ScreenApi.register(r);
        ScreenshotApi.register(r);
        if (net.neoforged.fml.ModList.get().isLoaded("ftbquests")) dev.allay.integration.ftbquests.FtbQuestsClientApi.register(r);
        if (net.neoforged.fml.ModList.get().isLoaded("ae2")) dev.allay.integration.ae2.Ae2ClientApi.register(r);
        dev.allay.knowledge.KnowledgeApi.clientManagers = () -> {
            var mc = net.minecraft.client.Minecraft.getInstance();
            java.util.List<net.minecraft.server.packs.resources.ResourceManager> l = new java.util.ArrayList<>();
            l.add(mc.getResourceManager());
            if (mc.getSingleplayerServer() != null) l.add(mc.getSingleplayerServer().getResourceManager());
            return l;
        };
    }
}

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
    }
}

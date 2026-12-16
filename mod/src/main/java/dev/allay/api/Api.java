package dev.allay.api;

import dev.allay.bridge.RpcRegistry;

/** Registers the side-agnostic method groups. Client-only groups are added by AllayClient. */
public final class Api {
    private Api() {}

    public static void registerCommon(RpcRegistry<Ctx> r) {
        PlayerApi.register(r);
        WorldApi.register(r);
        RegistryApi.register(r);
        RecipeApi.register(r);
        ActionApi.register(r);
        dev.allay.combat.CombatApi.register(r);
        MenuApi.register(r);
        dev.allay.knowledge.KnowledgeApi.register(r);
        dev.allay.adapters.AdaptersApi.register(r);
        dev.allay.build.BuildApi.register(r);
    }

    /** Methods that need authoritative server data (registered on the server bridge and, for routing, the client). */
    public static void registerServer(RpcRegistry<Ctx> r) {
        BotApi.register(r);
        InspectApi.register(r);
        AdminApi.register(r);
        if (net.neoforged.fml.ModList.get().isLoaded("immersiveengineering")) dev.allay.integration.ie.IeApi.register(r);
    }
}

package dev.allay;

import dev.allay.config.AllayConfig;
import dev.allay.server.ServerEvents;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Common entry point. Registers no game content (blocks, items, ...) on purpose: a client with Allay must be
 * able to join servers without it. See CLAUDE.md "Hard rules".
 */
@Mod(AllayMod.MOD_ID)
public final class AllayMod {
    public static final String MOD_ID = "allaymcp";

    public AllayMod(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, AllayConfig.COMMON_SPEC);
        NeoForge.EVENT_BUS.register(new ServerEvents());
        modBus.addListener(dev.allay.net.TunnelPayload::register);
        dev.allay.adapters.Adapters.reload(net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get());
        dev.allay.combat.CombatData.reload(net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get());
    }

    public static String version() {
        return ModList.get().getModContainerById(MOD_ID)
                .map(c -> c.getModInfo().getVersion().toString())
                .orElse("dev");
    }
}

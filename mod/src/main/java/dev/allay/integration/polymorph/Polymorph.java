package dev.allay.integration.polymorph;

import dev.allay.integration.Reflect;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.fml.ModList;

/**
 * Polymorph lets a player choose among crafting recipes with the same pattern; the server then crafts the chosen one,
 * not the first match. Selecting goes through Polymorph's own message, the one its recipe button sends, by reflection.
 */
public final class Polymorph {
    private static final String API = "com.illusivesoulworks.polymorph.api.PolymorphApi";
    private static final String PACKET = "com.illusivesoulworks.polymorph.common.network.client.CPacketPlayerRecipeSelection";

    private Polymorph() {}

    public static boolean loaded() {
        return ModList.get() != null && ModList.get().isLoaded("polymorph");
    }

    /** Makes {@code recipe} the player's choice for grids it matches. Returns false when Polymorph is absent or the call fails. */
    public static boolean select(Player p, ResourceLocation recipe) {
        if (!loaded()) return false;
        try {
            if (p instanceof ServerPlayer sp) {
                // A bot or a server-side actor: what the server does on receiving the message.
                Class<?> pk = Reflect.cls(PACKET);
                Object msg = pk.getConstructor(ResourceLocation.class).newInstance(recipe);
                pk.getMethod("handle", pk, ServerPlayer.class).invoke(null, msg, sp);
            } else {
                Class<?> api = Reflect.cls(API);
                Object net = api.getMethod("getNetwork").invoke(api.getMethod("getInstance").invoke(null));
                Reflect.cls("com.illusivesoulworks.polymorph.api.common.base.IPolymorphNetwork")
                        .getMethod("sendPlayerRecipeSelectionC2S", ResourceLocation.class).invoke(net, recipe);
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }
}

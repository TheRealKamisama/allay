package dev.allay.server.bot;

import com.mojang.authlib.GameProfile;
import dev.allay.bridge.RpcException;
import dev.allay.config.AllayConfig;
import dev.allay.server.ServerPlayerActor;
import dev.allay.server.ServerRuntime;
import java.util.List;
import java.util.regex.Pattern;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Spawns and removes bot players. Bots use offline-mode UUIDs derived from their name (no Mojang lookups), and
 * their player data is saved like anyone else's, so a re-spawned bot keeps its inventory and position.
 */
public final class BotManager {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");

    private BotManager() {}

    public static List<ServerPlayerActor> bots(ServerRuntime rt) {
        return rt.actors().values().stream().filter(ServerPlayerActor::isBot).toList();
    }

    public static ServerPlayerActor spawn(ServerRuntime rt, String name, @Nullable ServerLevel level, @Nullable Vec3 pos,
                                          @Nullable GameType mode) {
        MinecraftServer server = rt.server();
        if (!NAME.matcher(name).matches()) throw RpcException.invalidParams("bot names are 3-16 characters of A-Z, a-z, 0-9 and _");
        if (server.getPlayerList().getPlayerByName(name) != null) {
            throw RpcException.failed("name_taken", "a player named " + name + " is already online");
        }
        int max = AllayConfig.MAX_BOTS.get();
        if (bots(rt).size() >= max) throw RpcException.failed("bot_limit", "the server allows at most " + max + " bots (server_bridge.max_bots)");

        GameProfile profile = new GameProfile(UUIDUtil.createOfflinePlayerUUID(name), name);
        ServerLevel start = level != null ? level : server.overworld();
        AllayBot bot = new AllayBot(server, start, profile);
        server.getPlayerList().placeNewPlayer(new BotConnection(), bot, new CommonListenerCookie(profile, 0, ClientInformation.createDefault(), false, net.neoforged.neoforge.network.connection.ConnectionType.OTHER));
        if (level != null || pos != null) {
            ServerLevel l = level != null ? level : bot.serverLevel();
            Vec3 p = pos != null ? pos : bot.position();
            bot.teleportTo(l, p.x, p.y, p.z, bot.getYRot(), bot.getXRot());
        }
        if (mode != null) bot.setGameMode(mode);
        bot.showAllSkinLayers();
        ServerPlayerActor actor = new ServerPlayerActor(bot);
        rt.registerActor(actor);
        return actor;
    }

    public static void despawn(ServerRuntime rt, ServerPlayerActor actor) {
        if (!actor.isBot()) throw RpcException.invalidParams(actor.name() + " is not a bot");
        rt.removeActor(actor.player().getUUID());
        AllayBot.forget(actor.player().getUUID());
        ServerPlayer p = actor.player();
        p.connection.onDisconnect(new DisconnectionDetails(Component.literal("Bot removed")));
    }
}

package dev.allay.mixin;

import dev.allay.server.bot.AllayBot;
import dev.allay.server.bot.BotPacketListener;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import com.mojang.authlib.GameProfile;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Bot support: bots get their packet-dropping listener from the very first packet of the login sequence, and stay
 * bots when they respawn (vanilla would replace them with a plain ServerPlayer).
 */
@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Redirect(
            method = "placeNewPlayer",
            at = @At(value = "NEW", target = "net/minecraft/server/network/ServerGamePacketListenerImpl"))
    private ServerGamePacketListenerImpl allaymcp$botListener(MinecraftServer server, Connection connection, ServerPlayer player, CommonListenerCookie cookie) {
        if (player instanceof AllayBot) return new BotPacketListener(server, connection, player, cookie);
        return new ServerGamePacketListenerImpl(server, connection, player, cookie);
    }

    @Redirect(
            method = "respawn",
            at = @At(value = "NEW", target = "net/minecraft/server/level/ServerPlayer"))
    private ServerPlayer allaymcp$respawnBot(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation info, ServerPlayer old, boolean keepInventory, net.minecraft.world.entity.Entity.RemovalReason reason) {
        if (old instanceof AllayBot) return new AllayBot(server, level, profile);
        return new ServerPlayer(server, level, profile, info);
    }
}

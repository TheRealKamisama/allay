package dev.allay.server.bot;

import java.util.Set;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.RelativeMovement;
import org.jetbrains.annotations.Nullable;

/**
 * Game packet listener for bots. Outgoing packets are dropped before NeoForge's channel checks (a bot negotiated
 * no channels, and mods broadcasting payloads to all players must not crash). Knockback, normally applied by
 * the client, is applied directly.
 */
public final class BotPacketListener extends ServerGamePacketListenerImpl {
    public BotPacketListener(MinecraftServer server, Connection connection, ServerPlayer player, CommonListenerCookie cookie) {
        super(server, connection, player, cookie);
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener) {
        if (packet instanceof ClientboundSetEntityMotionPacket m && m.getId() == player.getId()) {
            player.setDeltaMovement(m.getXa(), m.getYa(), m.getZa());
        }
    }

    @Override
    public void teleport(double x, double y, double z, float yaw, float pitch, Set<RelativeMovement> relative) {
        super.teleport(x, y, z, yaw, pitch, relative);
        // No client will confirm the teleport: accept it immediately.
        if (player.serverLevel().getPlayerByUUID(player.getUUID()) != null) {
            resetPosition();
            player.serverLevel().getChunkSource().move(player);
        }
    }
}

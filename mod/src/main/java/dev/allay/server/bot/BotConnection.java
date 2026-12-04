package dev.allay.server.bot;

import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import org.jetbrains.annotations.Nullable;

/** A connection with nobody on the other end. Everything sent to a bot is dropped. */
public final class BotConnection extends Connection {
    public BotConnection() {
        super(PacketFlow.SERVERBOUND);
        // NeoForge stores negotiated payload channels as Netty channel attributes; give it somewhere to look.
        this.channel = new EmbeddedChannel();
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener, boolean flush) {}

    @Override
    public boolean isConnected() {
        return true;
    }

    @Override
    public void setReadOnly() {}

    @Override
    public void handleDisconnection() {}

    @Override
    public void setListenerForServerboundHandshake(PacketListener packetListener) {}

    @Override
    public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> protocolInfo, T packetListener) {}

    @Override
    public void setupOutboundProtocol(ProtocolInfo<?> protocolInfo) {}

    @Override
    public void flushChannel() {}
}

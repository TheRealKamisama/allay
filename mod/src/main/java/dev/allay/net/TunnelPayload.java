package dev.allay.net;

import dev.allay.AllayMod;
import java.util.function.BiConsumer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import org.jetbrains.annotations.Nullable;

/**
 * One JSON-RPC message (request, response or event) carried over the game connection between an Allay client and
 * an Allay server. Registered as an <b>optional</b> payload, so either side may lack Allay.
 */
public record TunnelPayload(String json) implements CustomPacketPayload {
    /** Large responses are split by NeoForge; this caps a single message. */
    public static final int MAX_CHARS = 2_000_000;

    public static final Type<TunnelPayload> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(AllayMod.MOD_ID, "rpc"));
    public static final StreamCodec<FriendlyByteBuf, TunnelPayload> CODEC =
            ByteBufCodecs.stringUtf8(MAX_CHARS).map(TunnelPayload::new, TunnelPayload::json).cast();

    /** Set by the client entry point; common code must not reference client classes. */
    public static volatile @Nullable BiConsumer<TunnelPayload, IPayloadContext> clientHandler;

    @Override
    public Type<TunnelPayload> type() {
        return TYPE;
    }

    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar r = event.registrar("1").optional();
        r.playBidirectional(TYPE, CODEC, (payload, ctx) -> {
            if (ctx.flow().isServerbound()) {
                dev.allay.server.ServerTunnel.receive(payload, ctx);
            } else {
                BiConsumer<TunnelPayload, IPayloadContext> h = clientHandler;
                if (h != null) h.accept(payload, ctx);
            }
        });
    }
}

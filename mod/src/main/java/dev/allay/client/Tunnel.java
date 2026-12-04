package dev.allay.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.allay.api.Ctx;
import dev.allay.bridge.Params;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.Session;
import dev.allay.net.TunnelPayload;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client end of the client→server tunnel: forwards SERVER methods over an optional payload to the Allay server
 * mod, which runs them with the scopes it grants this player. Server events are re-broadcast to local sessions.
 */
public final class Tunnel {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/tunnel");
    private static final AtomicLong IDS = new AtomicLong();
    private static final Map<Long, CompletableFuture<Object>> PENDING = new ConcurrentHashMap<>();

    private Tunnel() {}

    public static boolean serverHasAllay() {
        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener c = mc.getConnection();
        return c != null && mc.getSingleplayerServer() == null && c.hasChannel(TunnelPayload.TYPE);
    }

    public static CompletableFuture<Object> forward(RpcMethod<Ctx> m, Session s, Params p) {
        long id = IDS.incrementAndGet();
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", id);
        req.addProperty("method", m.name());
        req.add("params", p.raw());
        CompletableFuture<Object> f = new CompletableFuture<>();
        PENDING.put(id, f);
        f.whenComplete((r, t) -> {
            if (PENDING.remove(id) != null && f.isCancelled()) cancelRemote(id);
        });
        send(req.toString());
        return f;
    }

    private static void cancelRemote(long id) {
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", IDS.incrementAndGet());
        req.addProperty("method", "rpc.cancel");
        JsonObject params = new JsonObject();
        params.addProperty("id", id);
        req.add("params", params);
        send(req.toString());
    }

    private static void send(String json) {
        Minecraft.getInstance().execute(() -> {
            if (Minecraft.getInstance().getConnection() != null) PacketDistributor.sendToServer(new TunnelPayload(json));
        });
    }

    /** Payload from the server: a response to one of our calls, or an event. */
    static void receive(TunnelPayload payload, IPayloadContext ctx) {
        JsonObject msg;
        try {
            msg = JsonParser.parseString(payload.json()).getAsJsonObject();
        } catch (RuntimeException e) {
            LOG.warn("Malformed tunnel message from server");
            return;
        }
        if (msg.has("method") && "event".equals(msg.get("method").getAsString())) {
            JsonObject params = msg.getAsJsonObject("params");
            ClientBridge b = ClientBridge.get();
            if (b != null && params != null) b.broadcast("server." + params.get("type").getAsString(), params.get("data"));
            return;
        }
        JsonElement idEl = msg.get("id");
        if (idEl == null || !idEl.isJsonPrimitive()) return;
        CompletableFuture<Object> f = PENDING.remove(idEl.getAsLong());
        if (f == null) return;
        if (msg.has("error")) {
            JsonObject err = msg.getAsJsonObject("error");
            JsonObject data = err.has("data") && err.get("data").isJsonObject() ? err.getAsJsonObject("data") : null;
            f.completeExceptionally(new RpcException(err.get("code").getAsInt(), err.get("message").getAsString(), data));
        } else {
            f.complete(msg.get("result"));
        }
    }

    /** Fails everything in flight (on disconnect). */
    static void reset() {
        for (var f : PENDING.values()) f.completeExceptionally(RpcException.unavailable("disconnected from the server"));
        PENDING.clear();
    }
}

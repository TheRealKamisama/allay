package dev.allay.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.allay.bridge.Principal;
import dev.allay.bridge.Scope;
import dev.allay.bridge.Session;
import dev.allay.config.AllayConfig;
import dev.allay.net.TunnelPayload;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Server end of the client→server tunnel: each player whose client runs Allay gets a session on the server's
 * dispatcher, with scopes from the server config (players vs operators). No token is needed: the game connection
 * already authenticated the player, and the server decides what that player may do.
 */
public final class ServerTunnel {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/tunnel");
    public static final String PLAYER_ATTR = "tunnel_player";
    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();

    private ServerTunnel() {}

    static Set<Scope> grantedScopes(ServerPlayer p) {
        boolean op = p.hasPermissions(2);
        var list = op ? AllayConfig.TUNNEL_OP_SCOPES.get() : AllayConfig.TUNNEL_SCOPES.get();
        Set<Scope> s = Scope.parseAll(list.stream().map(String::valueOf).toList());
        return s.isEmpty() ? EnumSet.noneOf(Scope.class) : s;
    }

    public static void receive(TunnelPayload payload, IPayloadContext ctx) {
        if (!(ctx.player() instanceof ServerPlayer player)) return;
        handle(player, payload.json(), text -> {
            ServerPlayer p = player.server.getPlayerList().getPlayer(player.getUUID());
            if (p != null) player.server.execute(() -> PacketDistributor.sendToPlayer(p, new TunnelPayload(text)));
        });
    }

    /** Handles one tunnelled JSON-RPC message from {@code player}; replies go to {@code sink}. Visible for tests. */
    public static void handle(ServerPlayer player, String json, java.util.function.Consumer<String> sink) {
        ServerBridge bridge = ServerBridge.get();
        if (bridge == null) return;
        Set<Scope> scopes = grantedScopes(player);
        if (scopes.isEmpty()) {
            sink.accept(error(json, "the server does not allow Allay tunnel calls"));
            return;
        }
        Session s = SESSIONS.get(player.getUUID());
        if (s == null || !s.principal().scopes().equals(scopes)) {
            // First call, or the player's operator status changed: start over with the new grant.
            if (s != null) s.cancelAll();
            s = open(player, scopes, sink);
            SESSIONS.put(player.getUUID(), s);
        }
        bridge.dispatcher().handle(s, json);
    }

    private static Session open(ServerPlayer player, Set<Scope> scopes, java.util.function.Consumer<String> sink) {
        UUID id = player.getUUID();
        Session.Outbound out = new Session.Outbound() {
            @Override
            public void send(String text) {
                if (text.length() > TunnelPayload.MAX_CHARS) {
                    text = error(text, "response too large for the tunnel; ask for less (limit/detail parameters)");
                }
                sink.accept(text);
            }

            @Override
            public boolean isOpen() {
                return player.server.getPlayerList().getPlayer(id) != null;
            }

            @Override
            public void close() {
                SESSIONS.remove(id);
            }
        };
        Session s = new Session(new Principal("tunnel:" + player.getGameProfile().getName(), scopes), out, 50,
                AllayConfig.SERVER_ACT_RATE.get());
        s.setAttr(PLAYER_ATTR, id);
        LOG.info("Allay tunnel opened for {} with scopes {}", player.getGameProfile().getName(), scopes);
        return s;
    }

    /** A JSON-RPC error response carrying the id of {@code request} (if it parses). */
    static String error(String request, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        try {
            JsonElement id = com.google.gson.JsonParser.parseString(request).getAsJsonObject().get("id");
            o.add("id", id);
        } catch (RuntimeException e) {
            o.add("id", com.google.gson.JsonNull.INSTANCE);
        }
        JsonObject err = new JsonObject();
        err.addProperty("code", dev.allay.bridge.RpcException.FORBIDDEN);
        err.addProperty("message", message);
        o.add("error", err);
        return o.toString();
    }

    public static void onLogout(ServerPlayer p) {
        Session s = SESSIONS.remove(p.getUUID());
        if (s != null) s.cancelAll();
    }

    static void closeAll() {
        SESSIONS.values().forEach(Session::cancelAll);
        SESSIONS.clear();
    }

    /** Sends an event to one player's tunnel session, if it has one. */
    static void sendTo(UUID player, String type, JsonElement data) {
        Session s = SESSIONS.get(player);
        if (s != null) s.sendEvent(type, data);
    }
}

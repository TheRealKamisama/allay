package dev.allay.server;

import com.google.gson.JsonObject;
import dev.allay.AllayMod;
import dev.allay.api.Api;
import dev.allay.api.Ctx;
import dev.allay.api.GameHost;
import dev.allay.bridge.AuditLog;
import dev.allay.bridge.BridgeServer;
import dev.allay.bridge.Dispatcher;
import dev.allay.bridge.Json;
import dev.allay.bridge.Params;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.bridge.Scope;
import dev.allay.bridge.Session;
import dev.allay.bridge.TokenStore;
import dev.allay.config.AllayConfig;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.SharedConstants;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The dedicated-server bridge: token-authenticated, acts through bots or (admin) named players. */
public final class ServerBridge extends GameHost {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/server");
    private static @Nullable ServerBridge instance;

    private final ServerRuntime runtime;
    private final RpcRegistry<Ctx> registry = new RpcRegistry<>();
    private final Dispatcher<Ctx> dispatcher;
    private final AuditLog audit;
    private @Nullable BridgeServer transport;
    private int port = -1;

    private ServerBridge(ServerRuntime runtime, AuditLog audit) {
        this.runtime = runtime;
        this.audit = audit;
        Api.registerCommon(registry);
        Api.registerServer(registry);
        this.dispatcher = new Dispatcher<>(registry, this, audit);
    }

    private BridgeServer transport(TokenStore tokens, int port) {
        return new BridgeServer(new BridgeServer.Settings(
                "server",
                AllayConfig.SERVER_BIND.get(),
                port,
                "/allay",
                256 * 1024,
                50,
                AllayConfig.SERVER_ACT_RATE.get(),
                AllayConfig.ALLOW_BROWSER_ORIGINS.get()), tokens, dispatcher, s -> {}, s -> {});
    }

    /**
     * Creates the server-side host (registry + dispatcher, used by the tunnel and singleplayer routing) and, on
     * dedicated servers or when configured, the WebSocket transport.
     */
    static void start(MinecraftServer server, ServerRuntime runtime) {
        try {
            AuditLog audit = new AuditLog(FMLPaths.GAMEDIR.get().resolve("logs/allaymcp-audit.log"));
            ServerBridge b = new ServerBridge(runtime, audit);
            instance = b;
            if (!AllayConfig.SERVER_ENABLED.get()) return;
            if (!server.isDedicatedServer() && !AllayConfig.SERVER_ON_INTEGRATED.get()) return;
            Path dir = FMLPaths.CONFIGDIR.get().resolve("allaymcp");
            TokenStore tokens = TokenStore.loadOrCreateJson(dir.resolve("tokens.json"));
            b.transport = b.transport(tokens, AllayConfig.SERVER_PORT.get());
            b.port = b.transport.start();
            LOG.info("Allay server bridge ready; tokens in {}", dir.resolve("tokens.json"));
        } catch (Exception e) {
            LOG.error("Failed to start the Allay server bridge", e);
        }
    }

    /** In-world tests: open a WebSocket transport on an ephemeral port with known tokens. */
    public static synchronized ServerBridge startForTests(String token) throws Exception {
        ServerBridge b = instance;
        if (b == null) throw new IllegalStateException("server bridge host not started");
        if (b.transport != null) return b;
        TokenStore tokens = new TokenStore();
        tokens.add("test-admin", token, java.util.EnumSet.of(Scope.ADMIN));
        tokens.add("test-reader", token + "-reader", java.util.EnumSet.of(Scope.READ));
        b.transport = b.transport(tokens, 0);
        b.port = b.transport.start();
        return b;
    }

    public int port() {
        return port;
    }

    public Dispatcher<Ctx> dispatcher() {
        return dispatcher;
    }

    static void stop() {
        ServerBridge b = instance;
        instance = null;
        if (b != null) {
            if (b.transport != null) b.transport.stop();
            ServerTunnel.closeAll();
            try {
                b.audit.close();
            } catch (Exception ignored) {
                // closing on shutdown
            }
        }
    }

    public static @Nullable ServerBridge get() {
        return instance;
    }

    /** Pushes an event to every WebSocket session of the server bridge (tunnel sessions get only their own events). */
    public void broadcast(String type, com.google.gson.JsonElement data) {
        if (transport != null) for (Session s : transport.sessions()) s.sendEvent(type, data);
        var relay = localRelay;
        if (relay != null) relay.accept(type, data);
    }

    /**
     * Set by the client bridge so that, in singleplayer (no server WebSocket), server-side events such as a bot's
     * finished task or a message to a bot still reach the agent. A plain callback: no client classes here.
     */
    public static volatile java.util.function.@Nullable BiConsumer<String, com.google.gson.JsonElement> localRelay;

    @Override
    public String bridgeName() {
        return "server";
    }

    @Override
    public JsonObject hello(Session s) {
        JsonObject o = new JsonObject();
        o.addProperty("protocol", Dispatcher.PROTOCOL);
        o.addProperty("mod_version", AllayMod.version());
        o.addProperty("minecraft", SharedConstants.getCurrentVersion().getName());
        o.addProperty("side", "server");
        o.addProperty("mode", "server");
        o.add("scopes", Json.strings(s.scopes().stream().map(Scope::id).toList()));
        o.addProperty("principal", s.principal().name());
        JsonObject features = new JsonObject();
        features.addProperty("max_bots", AllayConfig.MAX_BOTS.get());
        features.addProperty("online_players", runtime.server().getPlayerCount());
        o.add("features", features);
        o.addProperty("hint", "This bridge has no player of its own: spawn a bot (bot_spawn) to act, or pass "
                + "'actor' with a bot name. World reads work without an actor.");
        return o;
    }

    @Override
    public @Nullable String unavailable(RpcMethod<Ctx> m, Session s) {
        if (m.need() == RpcMethod.Need.CLIENT) return "needs a game client (use the client bridge)";
        return null;
    }

    @Override
    public JsonObject describeParams(RpcMethod<Ctx> m) {
        if (m.need() == RpcMethod.Need.NONE) return m.params();
        JsonObject p = m.params().deepCopy();
        JsonObject props = p.getAsJsonObject("properties");
        if (m.usesActor() || m.name().startsWith("action.") || m.name().startsWith("menu.")) {
            props.add("actor", withDesc(Schema.str(), "Bot (or, with admin scope, online player) to act as. Default: "
                    + "the bot selected with bot_select, or the only bot."));
        }
        props.add("dimension", withDesc(Schema.str(), "Dimension for world reads without an actor, e.g. minecraft:the_nether"));
        return p;
    }

    private static JsonObject withDesc(JsonObject t, String d) {
        t.addProperty("description", d);
        return t;
    }

    @Override
    protected CompletableFuture<Object> route(RpcMethod<Ctx> m, Session s, Params p) {
        return runtime.run(m, s, p, () -> resolveActor(m, s, p));
    }

    private @Nullable ServerPlayerActor resolveActor(RpcMethod<Ctx> m, Session s, Params p) {
        String name = p.optStr("actor");
        if (name == null) name = s.attr("actor");
        java.util.UUID tunnelPlayer = s.attr(ServerTunnel.PLAYER_ATTR);
        if (tunnelPlayer != null) {
            // Tunnelled calls act as the connected player unless they name one of the bots.
            ServerPlayer self = runtime.server().getPlayerList().getPlayer(tunnelPlayer);
            if (name == null || (self != null && name.equalsIgnoreCase(self.getGameProfile().getName()))) {
                return self == null ? null : runtime.actorFor(self);
            }
        }
        List<ServerPlayerActor> bots = runtime.actors().values().stream().filter(ServerPlayerActor::isBot).toList();
        if (name == null) return bots.size() == 1 ? bots.get(0) : null;
        for (ServerPlayerActor b : bots) if (b.name().equalsIgnoreCase(name)) return b;
        ServerPlayer player = runtime.server().getPlayerList().getPlayerByName(name);
        if (player == null) throw RpcException.invalidParams("no bot or online player named " + name);
        if (m.scope() != Scope.READ && !s.allows(Scope.ADMIN)) {
            throw new RpcException(RpcException.FORBIDDEN, "acting as a real player needs the admin scope");
        }
        return runtime.actorFor(player);
    }
}

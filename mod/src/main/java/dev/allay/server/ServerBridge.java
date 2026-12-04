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
    private final BridgeServer transport;
    private final AuditLog audit;

    private int port;

    private ServerBridge(ServerRuntime runtime, TokenStore tokens, AuditLog audit, int port) {
        this.runtime = runtime;
        this.audit = audit;
        Api.registerCommon(registry);
        Api.registerServer(registry);
        Dispatcher<Ctx> dispatcher = new Dispatcher<>(registry, this, audit);
        this.transport = new BridgeServer(new BridgeServer.Settings(
                "server",
                AllayConfig.SERVER_BIND.get(),
                port,
                "/allay",
                256 * 1024,
                50,
                AllayConfig.SERVER_ACT_RATE.get(),
                AllayConfig.ALLOW_BROWSER_ORIGINS.get()), tokens, dispatcher, s -> {}, s -> {});
    }

    static void start(MinecraftServer server, ServerRuntime runtime) {
        if (!AllayConfig.SERVER_ENABLED.get()) return;
        if (!server.isDedicatedServer() && !AllayConfig.SERVER_ON_INTEGRATED.get()) return;
        try {
            Path dir = FMLPaths.CONFIGDIR.get().resolve("allaymcp");
            TokenStore tokens = TokenStore.loadOrCreateJson(dir.resolve("tokens.json"));
            AuditLog audit = new AuditLog(FMLPaths.GAMEDIR.get().resolve("logs/allaymcp-audit.log"));
            ServerBridge b = new ServerBridge(runtime, tokens, audit, AllayConfig.SERVER_PORT.get());
            b.port = b.transport.start();
            instance = b;
            LOG.info("Allay server bridge ready; tokens in {}", dir.resolve("tokens.json"));
        } catch (Exception e) {
            LOG.error("Failed to start the Allay server bridge", e);
        }
    }

    /** In-world tests: start a bridge on an ephemeral port with a known token. */
    public static ServerBridge startForTests(String token) throws Exception {
        if (instance != null) return instance;
        ServerRuntime rt = ServerRuntime.get();
        if (rt == null) throw new IllegalStateException("server runtime not started");
        TokenStore tokens = new TokenStore();
        tokens.add("test-admin", token, java.util.EnumSet.of(Scope.ADMIN));
        tokens.add("test-reader", token + "-reader", java.util.EnumSet.of(Scope.READ));
        AuditLog audit = new AuditLog(FMLPaths.GAMEDIR.get().resolve("logs/allaymcp-audit-test.log"));
        ServerBridge b = new ServerBridge(rt, tokens, audit, 0);
        b.port = b.transport.start();
        instance = b;
        return b;
    }

    public int port() {
        return port;
    }

    static void stop() {
        ServerBridge b = instance;
        instance = null;
        if (b != null) {
            b.transport.stop();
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

    /** Pushes an event to every server-bridge session. */
    public void broadcast(String type, com.google.gson.JsonElement data) {
        for (Session s : transport.sessions()) s.sendEvent(type, data);
    }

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

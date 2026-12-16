package dev.allay.client;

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
import dev.allay.bridge.Principal;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Scope;
import dev.allay.bridge.Session;
import dev.allay.bridge.TokenStore;
import dev.allay.config.AllayConfig;
import dev.allay.exec.MainThread;
import dev.allay.server.ServerRuntime;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The bridge inside the game client. Serves client methods locally and routes server methods when possible. */
public final class ClientBridge extends GameHost {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/client");
    private static @Nullable ClientBridge instance;

    final MainThread main = new MainThread("client", 8);
    private final RpcRegistry<Ctx> registry = new RpcRegistry<>();
    private @Nullable BridgeServer transport;
    private @Nullable AuditLog audit;
    private final Path tokenFile = FMLPaths.CONFIGDIR.get().resolve("allaymcp").resolve("client-token.txt");
    private @Nullable Boolean savedPauseOnLostFocus;

    public static @Nullable ClientBridge get() {
        return instance;
    }

    public static ClientBridge create() {
        ClientBridge b = new ClientBridge();
        Api.registerCommon(b.registry);
        Api.registerServer(b.registry);
        ClientApi.register(b.registry);
        // Server events of a singleplayer world (bots); public chat is already reported by the client itself.
        dev.allay.server.ServerBridge.localRelay = (type, data) -> {
            var mc = Minecraft.getInstance();
            if (type.equals("chat") || mc.getSingleplayerServer() == null) return;
            // What the agent itself (the local player) says to its bots is no news to it.
            if (type.equals("chat_to_bot") && data.isJsonObject() && mc.player != null && data.getAsJsonObject().has("from")
                    && data.getAsJsonObject().get("from").getAsString().equalsIgnoreCase(mc.player.getGameProfile().getName())) return;
            b.broadcast(type, data);
        };
        instance = b;
        return b;
    }

    public RpcRegistry<Ctx> registry() {
        return registry;
    }

    public Path tokenFile() {
        return tokenFile;
    }

    public void start() {
        if (!AllayConfig.CLIENT_ENABLED.get()) {
            LOG.info("Allay client bridge disabled in config");
            return;
        }
        try {
            String token = TokenStore.loadOrCreateTokenFile(tokenFile);
            TokenStore tokens = new TokenStore();
            tokens.add("client", token, Scope.parseAll(AllayConfig.CLIENT_SCOPES.get().stream().map(String::valueOf).toList()));
            audit = new AuditLog(FMLPaths.GAMEDIR.get().resolve("logs/allaymcp-audit.log"));
            Dispatcher<Ctx> dispatcher = new Dispatcher<>(registry, this, audit);
            transport = new BridgeServer(new BridgeServer.Settings(
                    "client",
                    AllayConfig.CLIENT_BIND.get(),
                    AllayConfig.CLIENT_PORT.get(),
                    "/allay",
                    256 * 1024,
                    50,
                    AllayConfig.CLIENT_ACT_RATE.get(),
                    AllayConfig.ALLOW_BROWSER_ORIGINS.get()),
                    tokens, dispatcher, this::onOpen, this::onClose);
            transport.start();
            LOG.info("Allay client bridge token file: {}", tokenFile);
        } catch (Exception e) {
            LOG.error("Failed to start the Allay client bridge", e);
        }
    }

    public boolean hasSessions() {
        return transport != null && !transport.sessions().isEmpty();
    }

    public void broadcast(String type, com.google.gson.JsonElement data) {
        if (transport == null) return;
        for (Session s : transport.sessions()) s.sendEvent(type, data);
    }

    private void onOpen(Session s) {
        TextCapture.enabled = true;
        main.execute(() -> {
            if (AllayConfig.CLIENT_NO_PAUSE.get() && savedPauseOnLostFocus == null) {
                var opts = Minecraft.getInstance().options;
                savedPauseOnLostFocus = opts.pauseOnLostFocus;
                opts.pauseOnLostFocus = false;
            }
        });
    }

    private void onClose(Session s) {
        main.execute(() -> {
            if (!hasSessions()) {
                TextCapture.enabled = false;
                ClientActor.INSTANCE.tasks().cancel("agent disconnected");
                // Nobody is left to ask for a guard: the person at the keyboard has the player to themselves.
                if (ClientActor.INSTANCE.present()) dev.allay.combat.Combat.of(ClientActor.INSTANCE).setGuard(null);
                if (savedPauseOnLostFocus != null) {
                    Minecraft.getInstance().options.pauseOnLostFocus = savedPauseOnLostFocus;
                    savedPauseOnLostFocus = null;
                }
            }
        });
    }

    /** Called from the client tick. */
    void tick() {
        main.setBudgetMillis(AllayConfig.TICK_BUDGET_MS.get());
        main.drain();
        if (ClientActor.INSTANCE.present()) {
            if (!ClientActor.INSTANCE.tasks().hasReflex()) dev.allay.combat.Combat.of(ClientActor.INSTANCE);
            ClientActor.INSTANCE.tasks().tick();
            if (!ClientActor.INSTANCE.tasks().busy() && hasSessions()) ClientActor.INSTANCE.idleTick();
        }
        ScreenApi.tick();
        if (events != null) events.tick();
    }

    private @Nullable ClientEvents events;

    /** Hooks client events (called once from AllayClient). */
    void registerEvents() {
        events = new ClientEvents(this);
        events.register();
    }

    // ---- Host ---------------------------------------------------------------------------------------------

    @Override
    public String bridgeName() {
        return "client";
    }

    public String mode() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return "menu";
        if (mc.hasSingleplayerServer()) return "singleplayer";
        if (Tunnel.serverHasAllay()) return "client_tunnel";
        return "client_only";
    }

    @Override
    public JsonObject hello(Session s) {
        JsonObject o = new JsonObject();
        o.addProperty("protocol", Dispatcher.PROTOCOL);
        o.addProperty("mod_version", AllayMod.version());
        o.addProperty("minecraft", SharedConstants.getCurrentVersion().getName());
        o.addProperty("side", "client");
        String mode = mode();
        o.addProperty("mode", mode);
        o.add("scopes", Json.strings(s.scopes().stream().map(Scope::id).toList()));
        if (ClientActor.INSTANCE.present()) {
            var p = ClientActor.INSTANCE.player();
            o.add("player", Json.obj("name", p.getGameProfile().getName(), "uuid", p.getUUID().toString()));
        }
        JsonObject f = new JsonObject();
        f.addProperty("server_methods", mode.equals("singleplayer") || mode.equals("client_tunnel"));
        f.addProperty("baritone", net.neoforged.fml.ModList.get().isLoaded("baritone"));
        o.add("features", f);
        if (mode.equals("menu")) o.addProperty("hint", "The game is at the title screen: most tools appear once a world is joined.");
        if (mode.equals("client_only")) o.addProperty("hint", "The server does not run Allay: only player-level observation and actions are available.");
        return o;
    }

    @Override
    public @Nullable String unavailable(RpcMethod<Ctx> m, Session s) {
        Minecraft mc = Minecraft.getInstance();
        switch (m.need()) {
            case NONE, CLIENT:
                return null;
            case ANY:
                return mc.level == null ? "no world loaded" : null;
            case SERVER:
                if (mc.level == null) return "no world loaded";
                if (mc.hasSingleplayerServer() || Tunnel.serverHasAllay()) return null;
                return "needs Allay installed on the server (or a singleplayer world)";
            default:
                return null;
        }
    }

    @Override
    protected CompletableFuture<Object> route(RpcMethod<Ctx> m, Session s, Params p) {
        if (m.need() == RpcMethod.Need.SERVER) {
            Minecraft mc = Minecraft.getInstance();
            IntegratedServer sp = mc.getSingleplayerServer();
            ServerRuntime rt = ServerRuntime.get();
            if (sp != null && rt != null) {
                var uuid = mc.player != null ? mc.player.getUUID() : null;
                return rt.run(m, s, p, () -> {
                    ServerPlayer sPlayer = uuid == null ? null : sp.getPlayerList().getPlayer(uuid);
                    return sPlayer == null ? null : rt.actorFor(sPlayer);
                });
            }
            if (Tunnel.serverHasAllay()) return Tunnel.forward(m, s, p);
            return CompletableFuture.failedFuture(RpcException.unavailable("needs Allay on the server"));
        }
        String actorName = p.optStr("actor");
        if (actorName != null && m.need() != RpcMethod.Need.NONE) {
            // Naming another player: a bot spawned in this singleplayer world acts on the integrated server. Never
            // fall back to the local player (the agent would believe the bot spoke or moved).
            Minecraft mc = Minecraft.getInstance();
            boolean self = mc.player != null && mc.player.getGameProfile().getName().equalsIgnoreCase(actorName);
            if (!self) {
                ServerRuntime rt = ServerRuntime.get();
                var bot = rt == null || mc.getSingleplayerServer() == null ? null : rt.actors().values().stream()
                        .filter(a -> a.isBot() && a.name().equalsIgnoreCase(actorName)).findFirst().orElse(null);
                if (bot == null) {
                    return CompletableFuture.failedFuture(RpcException.invalidParams("actor '" + actorName + "': no bot of that "
                            + "name in this world; without 'actor' the call acts as you"));
                }
                if (m.need() == RpcMethod.Need.CLIENT) {
                    return CompletableFuture.failedFuture(RpcException.invalidParams(m.name() + " works on your own game client only; bots have no screen"));
                }
                return rt.run(m, s, p, () -> bot);
            }
        }
        return main.submit(() -> {
            Minecraft mc = Minecraft.getInstance();
            Ctx ctx = new Ctx(s, p, mc.level, () -> ClientActor.INSTANCE.present() ? ClientActor.INSTANCE : null, null);
            return m.handler().handle(ctx);
        });
    }

    /** Lets tests and the tunnel construct sessions for local principals. */
    static Principal localPrincipal() {
        return new Principal("client", Scope.parseAll(AllayConfig.CLIENT_SCOPES.get().stream().map(String::valueOf).toList()));
    }
}

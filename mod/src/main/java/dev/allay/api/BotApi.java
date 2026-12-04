package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.bridge.Scope;
import dev.allay.server.ServerPlayerActor;
import dev.allay.server.ServerRuntime;
import dev.allay.server.bot.BotManager;
import java.util.Locale;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

/** Server-side bot players: real players in the player list, driven entirely by the agent. */
public final class BotApi {
    private BotApi() {}

    private static ServerRuntime rt() {
        ServerRuntime rt = ServerRuntime.get();
        if (rt == null) throw RpcException.unavailable("no server running");
        return rt;
    }

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("bot.spawn")
                .scope(Scope.BOT)
                .need(RpcMethod.Need.SERVER)
                .desc("Spawn a bot player that you control (it becomes the session's actor). A bot that existed before comes back "
                        + "with its saved inventory and position unless pos is given. Other players see it as a normal player.")
                .params(Schema.object()
                        .req("name", Schema.str(), "Player name, 3-16 chars [A-Za-z0-9_]")
                        .opt("pos", Schema.vec(), "Spawn point (default: saved position or world spawn)")
                        .opt("game_mode", Schema.enumOf("survival", "creative", "adventure", "spectator"), "Game mode (default: server default)"))
                .handler(c -> {
                    Vec3 pos = null;
                    if (c.p().has("pos")) {
                        double[] v = c.p().vec("pos");
                        pos = new Vec3(v[0], v[1], v[2]);
                    }
                    GameType mode = c.p().has("game_mode") ? GameType.byName(c.p().str("game_mode").toLowerCase(Locale.ROOT), null) : null;
                    if (c.p().has("game_mode") && mode == null) throw RpcException.invalidParams("bad game_mode");
                    ServerPlayerActor a = BotManager.spawn(rt(), c.p().str("name"), c.p().has("dimension") ? c.serverLevel() : null, pos, mode);
                    c.session().setAttr("actor", a.name());
                    return describe(a);
                }));

        r.register(RpcMethod.<Ctx>builder("bot.list")
                .need(RpcMethod.Need.SERVER)
                .desc("List bots, which one this session controls, and what each is doing.")
                .handler(c -> {
                    JsonArray arr = new JsonArray();
                    for (ServerPlayerActor a : BotManager.bots(rt())) arr.add(describe(a));
                    String sel = c.session().attr("actor");
                    JsonObject o = Json.obj("bots", arr);
                    if (sel != null) o.addProperty("selected", sel);
                    return o;
                }));

        r.register(RpcMethod.<Ctx>builder("bot.select")
                .scope(Scope.BOT)
                .need(RpcMethod.Need.SERVER)
                .desc("Make a bot the default actor of this session (other calls can still pass actor=<name>).")
                .params(Schema.object().req("name", Schema.str(), "Bot name"))
                .handler(c -> {
                    ServerPlayerActor a = find(c.p().str("name"));
                    c.session().setAttr("actor", a.name());
                    return describe(a);
                }));

        r.register(RpcMethod.<Ctx>builder("bot.despawn")
                .scope(Scope.BOT)
                .need(RpcMethod.Need.SERVER)
                .desc("Remove a bot. Its inventory and position are saved and restored by a later bot_spawn with the same name.")
                .params(Schema.object().req("name", Schema.str(), "Bot name"))
                .handler(c -> {
                    ServerPlayerActor a = find(c.p().str("name"));
                    BotManager.despawn(rt(), a);
                    if (a.name().equals(c.session().attr("actor"))) c.session().setAttr("actor", null);
                    return Json.obj("despawned", a.name());
                }));
    }

    private static ServerPlayerActor find(String name) {
        for (ServerPlayerActor a : BotManager.bots(rt())) if (a.name().equalsIgnoreCase(name)) return a;
        throw RpcException.invalidParams("no bot named " + name);
    }

    static JsonObject describe(ServerPlayerActor a) {
        var p = a.player();
        JsonObject o = new JsonObject();
        o.addProperty("name", a.name());
        o.add("pos", Ser.vec(p.position()));
        o.addProperty("dimension", p.level().dimension().location().toString());
        o.addProperty("health", Ser.round(p.getHealth()));
        o.addProperty("game_mode", Ser.lower(p.gameMode.getGameModeForPlayer()));
        var t = a.tasks().current();
        if (t != null) o.addProperty("task", t.name() + ": " + t.progress());
        return o;
    }
}

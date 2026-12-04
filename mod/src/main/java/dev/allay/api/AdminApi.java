package dev.allay.api;

import com.google.gson.JsonArray;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.bridge.Scope;
import java.util.UUID;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Administration through the vanilla command system (never arbitrary code). */
public final class AdminApi {
    private AdminApi() {}

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("admin.command")
                .scope(Scope.ADMIN)
                .need(RpcMethod.Need.SERVER)
                .desc("Run a server command and get its output, e.g. 'time set day', 'give AllayBot minecraft:iron_ingot 16', "
                        + "'forge tps'. On the server bridge it runs as the console (or as the actor with as_actor=true); "
                        + "through the client tunnel it always runs with the player's own permissions.")
                .params(Schema.object()
                        .req("command", Schema.str(), "Command without the leading slash")
                        .opt("as_actor", Schema.bool(false), "Run as the current actor instead of the console"))
                .handler(AdminApi::command));
    }

    static Object command(Ctx c) {
        MinecraftServer server = c.server();
        String cmd = c.p().str("command");
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        if (cmd.length() > 2000) throw RpcException.invalidParams("command too long");

        JsonArray output = new JsonArray();
        CommandSource collector = new CommandSource() {
            @Override
            public void sendSystemMessage(Component message) {
                if (output.size() < 100) output.add(message.getString());
            }

            @Override
            public boolean acceptsSuccess() {
                return true;
            }

            @Override
            public boolean acceptsFailure() {
                return true;
            }

            @Override
            public boolean shouldInformAdmins() {
                return false;
            }
        };

        CommandSourceStack source;
        UUID tunnelPlayer = c.session().attr(dev.allay.server.ServerTunnel.PLAYER_ATTR);
        if (tunnelPlayer != null) {
            ServerPlayer p = server.getPlayerList().getPlayer(tunnelPlayer);
            if (p == null) throw RpcException.unavailable("player offline");
            source = p.createCommandSourceStack().withSource(collector);
        } else if (c.p().bool("as_actor", false)) {
            if (!(c.actor().player() instanceof ServerPlayer p)) throw RpcException.unavailable("no server-side actor");
            source = p.createCommandSourceStack().withSource(collector);
        } else {
            source = server.createCommandSourceStack().withSource(collector);
        }
        int[] result = {0};
        boolean[] success = {false};
        source = source.withCallback((ok, value) -> {
            success[0] |= ok;
            result[0] = value;
        });
        server.getCommands().performPrefixedCommand(source, cmd);
        return Json.obj("success", success[0], "result", result[0], "output", output);
    }
}

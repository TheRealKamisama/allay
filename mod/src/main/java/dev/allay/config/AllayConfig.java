package dev.allay.config;

import java.util.List;
import net.neoforged.neoforge.common.ModConfigSpec;

/** All Allay settings. CLIENT = the client bridge, COMMON = the server bridge and server-side policy. */
public final class AllayConfig {
    private AllayConfig() {}

    // ---- client (config/allaymcp-client.toml) ----------------------------------------------------------------
    public static final ModConfigSpec CLIENT_SPEC;
    public static final ModConfigSpec.BooleanValue CLIENT_ENABLED;
    public static final ModConfigSpec.ConfigValue<String> CLIENT_BIND;
    public static final ModConfigSpec.IntValue CLIENT_PORT;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> CLIENT_SCOPES;
    public static final ModConfigSpec.BooleanValue CLIENT_ALLOW_COMMANDS;
    public static final ModConfigSpec.DoubleValue CLIENT_ACT_RATE;
    public static final ModConfigSpec.BooleanValue CLIENT_NO_PAUSE;
    public static final ModConfigSpec.BooleanValue CLIENT_SHOW_TOKEN_HINT;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> CLIENT_CHAT_TRUSTED;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> CLIENT_CHAT_IGNORED;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> CLIENT_CHAT_CALL_NAMES;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> BOT_CHAT_TRUSTED;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> BOT_CHAT_IGNORED;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> BOT_CHAT_CALL_NAMES;

    // ---- common / server (config/allaymcp-common.toml) ------------------------------------------------------
    public static final ModConfigSpec COMMON_SPEC;
    public static final ModConfigSpec.BooleanValue SERVER_ENABLED;
    public static final ModConfigSpec.BooleanValue SERVER_ON_INTEGRATED;
    public static final ModConfigSpec.ConfigValue<String> SERVER_BIND;
    public static final ModConfigSpec.IntValue SERVER_PORT;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> TUNNEL_SCOPES;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> TUNNEL_OP_SCOPES;
    public static final ModConfigSpec.IntValue MAX_BOTS;
    public static final ModConfigSpec.DoubleValue SERVER_ACT_RATE;

    // ---- shared limits ----------------------------------------------------------------------------------------
    public static final ModConfigSpec.IntValue TICK_BUDGET_MS;
    public static final ModConfigSpec.IntValue MAX_SCAN_VOLUME;
    public static final ModConfigSpec.BooleanValue ALLOW_BROWSER_ORIGINS;

    static {
        ModConfigSpec.Builder c = new ModConfigSpec.Builder();
        c.comment("The client bridge lets a local MCP server observe and control this game client.").push("bridge");
        CLIENT_ENABLED = c.comment("Start the client bridge when the game starts.").define("enabled", true);
        CLIENT_BIND = c.comment("Address to bind. Keep 127.0.0.1 unless you know what you are doing.")
                .define("bind_address", "127.0.0.1");
        CLIENT_PORT = c.defineInRange("port", 25580, 0, 65535);
        CLIENT_SCOPES = c.comment("Scopes granted to the client token (read, act, build, bot, admin). "
                        + "On servers running Allay the server may narrow these further.")
                .defineListAllowEmpty("scopes", List.of("read", "act", "build", "admin"), () -> "read", o -> o instanceof String);
        CLIENT_ALLOW_COMMANDS = c.comment("Allow the agent to send chat commands (/...). The server still checks permissions.")
                .define("allow_commands", true);
        CLIENT_ACT_RATE = c.comment("Max action calls per second (anti-spam / anti-cheat friendliness).")
                .defineInRange("actions_per_second", 8.0, 0.5, 100.0);
        CLIENT_NO_PAUSE = c.comment("Disable 'pause on lost focus' while an agent is connected, so singleplayer keeps running.")
                .define("disable_pause_on_lost_focus", true);
        CLIENT_SHOW_TOKEN_HINT = c.comment("Show a chat hint with the token file location when joining a world.")
                .define("show_connect_hint", true);
        c.pop();
        c.comment("Talking to other players in multiplayer. The agent sees who is trusted but cannot change these lists.").push("chat");
        CLIENT_CHAT_TRUSTED = c.comment("Players whose requests (whispers, messages naming the agent) the agent may act on.")
                .defineListAllowEmpty("trusted_players", List.of(), () -> "", o -> o instanceof String);
        CLIENT_CHAT_IGNORED = c.comment("Players whose messages are never shown to the agent as addressed to it.")
                .defineListAllowEmpty("ignored_players", List.of(), () -> "", o -> o instanceof String);
        CLIENT_CHAT_CALL_NAMES = c.comment("Extra names the agent answers to in public chat, besides the player name.")
                .defineListAllowEmpty("call_names", List.of(), () -> "", o -> o instanceof String);
        c.pop();
        CLIENT_SPEC = c.build();

        ModConfigSpec.Builder s = new ModConfigSpec.Builder();
        s.comment("The server bridge runs on dedicated servers. Tokens live in config/allaymcp/tokens.json.").push("server_bridge");
        SERVER_ENABLED = s.define("enabled", true);
        SERVER_ON_INTEGRATED = s.comment("Also start the server bridge for singleplayer/LAN worlds (normally the client bridge covers them).")
                .define("enable_on_integrated_server", false);
        SERVER_BIND = s.comment("Address to bind. Use a TLS reverse proxy if you expose this beyond localhost.")
                .define("bind_address", "127.0.0.1");
        SERVER_PORT = s.defineInRange("port", 25581, 0, 65535);
        MAX_BOTS = s.comment("Maximum number of bot players at once.").defineInRange("max_bots", 4, 0, 64);
        SERVER_ACT_RATE = s.defineInRange("actions_per_second", 20.0, 0.5, 200.0);
        s.pop();
        s.comment("Clients running Allay can forward privileged calls over the game connection (no extra port).").push("tunnel");
        TUNNEL_SCOPES = s.comment("Scopes granted to ordinary players' tunnelled calls. Empty disables the tunnel.")
                .defineListAllowEmpty("player_scopes", List.of("read"), () -> "read", o -> o instanceof String);
        TUNNEL_OP_SCOPES = s.comment("Scopes granted to operators (permission level >= 2).")
                .defineListAllowEmpty("op_scopes", List.of("read", "act", "build", "bot", "admin"), () -> "read", o -> o instanceof String);
        s.pop();
        s.comment("Chat to bots (bot.spawn). The agent sees who is trusted but cannot change these lists.").push("bot_chat");
        BOT_CHAT_TRUSTED = s.comment("Players whose requests to a bot the agent may act on.")
                .defineListAllowEmpty("trusted_players", List.of(), () -> "", o -> o instanceof String);
        BOT_CHAT_IGNORED = s.comment("Players whose messages are never shown to the agent as addressed to a bot.")
                .defineListAllowEmpty("ignored_players", List.of(), () -> "", o -> o instanceof String);
        BOT_CHAT_CALL_NAMES = s.comment("Extra names every bot answers to in public chat, besides its own name.")
                .defineListAllowEmpty("call_names", List.of(), () -> "", o -> o instanceof String);
        s.pop();
        s.push("limits");
        TICK_BUDGET_MS = s.comment("Max milliseconds per tick spent on bridge requests.").defineInRange("tick_budget_ms", 8, 1, 50);
        MAX_SCAN_VOLUME = s.comment("Max blocks examined by a single world.scan call.").defineInRange("max_scan_volume", 65536, 1024, 2_000_000);
        ALLOW_BROWSER_ORIGINS = s.comment("Accept WebSocket connections that carry a browser Origin header. Off blocks drive-by web pages.")
                .define("allow_browser_origins", false);
        s.pop();
        COMMON_SPEC = s.build();
    }
}

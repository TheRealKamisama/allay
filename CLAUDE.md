# Allay: notes for Claude and contributors

Allay lets AI agents play modded Minecraft through the Model Context Protocol, using structured data instead
of screenshots. It has two halves:

* **`mod/`**: a NeoForge **1.21.1** mod (mod id `allaymcp`, Java 21, package `dev.allay`). It runs an
  authenticated **WebSocket JSON-RPC bridge** inside the game client and/or the dedicated server.
* **`mcp/`**: a Node/TypeScript **stdio MCP server** (`allay-mcp`). It connects to one or more bridges and
  turns every bridge method into an MCP tool, then adds its own tools on top (craft planner, events, status).

The protocol contract is in `docs/protocol.md`. The mod's `rpc.describe` output is the single source of
truth for methods: the TS side builds tools dynamically from it, so **adding a Java method needs no TS
change**.

## Build, run, test

```bash
# Java 21 lives in ~/.local/share/jdks on the dev machine (no system JDK)
export JAVA_HOME=$(echo ~/.local/share/jdks/jdk-21*)

cd mod
./gradlew build            # compile + unit tests + jar (build/libs/allaymcp-*.jar)
./gradlew test             # JUnit tests (pure logic: auth, dispatcher, params)
./gradlew runServer        # dev dedicated server (run/); accept the EULA in run/eula.txt first
./gradlew runClient        # dev client
./gradlew runGameTestServer  # in-world GameTests, exits when done

cd ../mcp
npm ci && npm run build    # dist/index.js
npm test                   # vitest (mock bridge, planner)
```

Wiring into Claude Code:
`claude mcp add allay -e ALLAY_TOKEN_FILE=<gamedir>/config/allaymcp/client-token.txt -- node <repo>/mcp/dist/index.js`

Decompiled Minecraft + NeoForge sources for checking APIs are in `~/.cache/allay-ref/src` (unzipped from
`mod/build/moddev/artifacts/neoforge-*-sources.jar`). Check signatures there rather than guessing; 1.21.1
differs from both older and newer versions.

## Architecture (mod)

```
dev.allay
├─ AllayMod / AllayClient      entry points (common / Dist.CLIENT only)
├─ config/                     ModConfigSpec (client + server) and the token store
├─ bridge/                     transport + RPC core, no Minecraft logic
│   ├─ BridgeServer            Netty WebSocket server (netty-codec-http is Jar-in-Jar'd)
│   ├─ Dispatcher / Session    JSON-RPC parsing, scope checks, rate limits, events, audit
│   └─ RpcRegistry / RpcMethod / Schema / Params   method metadata + JSON Schema + typed params
├─ exec/MainThread             per-side task queue drained in tick events with a time budget
├─ actor/                      Actor abstraction (client LocalPlayer vs server ServerPlayer/bot),
│                              PathFinder, long-running Tasks (move, mine, build ...)
├─ api/                        method groups registered into RpcRegistry (world, player, recipes, ...)
├─ client/                     client-only: ClientBridge, ClientActor, screen capture, keys
├─ server/                     ServerBridge, ServerActor, bots (AllayBot + dummy connection), tunnel
├─ net/                        optional custom payloads (client <-> server tunnel)
├─ knowledge/                  guide books (Patchouli, GuideME, ...), quests, JEI-free knowledge index
├─ adapters/                   MachineAdapter registry: generic capabilities, CC:Tweaked, data-driven
└─ mixin/                      screen/HUD text capture, shift-tooltip forcing
```

### Operating modes (reported by `rpc.hello`)
* `client_only`: the remote server lacks Allay. Player-level reads and actions only.
* `client_tunnel`: the remote server runs Allay. SERVER-side methods are forwarded over optional payloads.
  Scopes are the intersection of the client token's scopes and what the server grants that player.
* `singleplayer`: the integrated server is in-process. SERVER methods run directly on its thread.
* `server`: the dedicated-server bridge. The actor is a bot (`bot.spawn`) or a named online player
  (admin only).

## Hard rules

1. **Threading.** Never touch `Level`, entities, block entities, menus or screens off the main thread.
   Handlers run on the main thread through `MainThread`. Netty threads only parse and serialise.
   Long work (scans, movement, mining) is a `Task` that advances once per tick.
2. **Never load or generate chunks from an RPC.** Check `level.hasChunkAt(pos)` (or `isLoaded`) before
   reading. Treat unloaded areas as unknown.
3. **Client compatibility.** The mod must register **no** blocks, items, entities, menus or other registry
   content, and only **optional** payloads. Otherwise a client with Allay cannot join servers without it.
   `displayTest="IGNORE_ALL_VERSION"` in `neoforge.mods.toml`.
4. **Client/server separation.** Anything under `client/` or touching `net.minecraft.client.*` must only be
   reached from `AllayClient` or from `Dist.CLIENT` guarded code. The dedicated server must load without
   client classes. Mixins that target client classes go in the `"client"` array of `allaymcp.mixins.json`.
5. **Security.**
   * Bridges bind `127.0.0.1` by default. Tokens are random, 32 bytes, stored in config files (never
     logged in full) and compared in constant time.
   * Every method declares a `Scope`.
   * Every non-read call is written to the audit log (`logs/allaymcp-audit.log`).
   * Chat and any text from other players are forwarded as **untrusted** (`untrusted: true`).
   * Never add a method that executes arbitrary code. `admin.command` runs commands through the vanilla
     permission system.
6. **Fair play.** Client actions go through the same packets as a human (`MultiPlayerGameMode`), respect
   reach, and are rate limited. Do not add methods that bypass server validation from the client.
7. **Bounded outputs.** Every list or scan has a `limit` or volume cap. Agents pay for tokens, so prefer
   summaries (`world.summary`) over dumps, and leave optional detail behind flags.

## Conventions

* Method names are `group.verb_noun` (snake_case after the dot): `world.block`, `action.move_to`,
  `menu.click`. The TS tool name replaces dots with underscores.
* Method descriptions are written **for the LLM**: say what it returns, when to use it, and its limits.
* JSON output is compact and uses snake_case keys. Item stacks go through `Serializers.item(...)`, positions
  through `Serializers.pos(...)`. Omit empty/default fields.
* Errors are `RpcException` with a code from `docs/protocol.md`. Put machine-readable detail in `data`.
* Optional mod integrations: use `ModList.get().isLoaded("modid")` and keep each integration in its own
  class so its types are only loaded when the mod is present. Prefer the data-driven adapter format and
  reflection over hard compile dependencies.
* Commits are small and logical, with an imperative subject (`Add world.scan method`).

## Status

See the "Roadmap" section of `README.md`. Update this file whenever architecture, commands or rules change.

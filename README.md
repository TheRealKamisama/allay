# Allay

**Let AI agents play modded Minecraft.** Allay is a NeoForge 1.21.1 mod plus an
[MCP](https://modelcontextprotocol.io) server. Agents such as Claude observe and act in the world through
structured data: blocks, machines, inventories, recipes, GUIs and guide books. No screenshots involved.
It is built for factory and tech modpacks (Create, Mekanism, AE2, GregTech, ...), but it works on the
game's own primitives, so most mods are understood without per-mod code.

```
AI agent ⇄ MCP (stdio) ⇄ allay-mcp ⇄ WebSocket JSON-RPC + token ⇄ Allay mod (client and/or server)
```

> Status: early development (v0.1). Expect breaking changes.

## Features

* **Works on any server.** As a client mod it observes and acts with the same packets a human would send,
  so it can join servers that don't have Allay installed.
* **More power when the server cooperates.** If the server also runs Allay, the client tunnels privileged
  queries over the game connection, so no extra port is needed. Examples: any machine's
  items/fluids/energy, full block-entity data, and per-player mod data. Server operators choose the scopes.
* **Dedicated-server bridge with bot players.** A token-authenticated bridge on the server can spawn real
  bot players that walk, mine, build and use machines, with no game client running.
* **Universal by design.** It relies on mechanisms every mod uses:
  * NeoForge capabilities
  * menus and slots
  * recipe serializers (full modded recipe data)
  * key mappings
  * text captured from any GUI or HUD
  * documentation: Patchouli and Modonomicon books, GuideME/AE2 guides, FTB Quests, Ponder and tooltip text,
    all searchable with `knowledge_search`
* **Agent helpers.** A deterministic crafting planner, summarised area views, pathfinding, and event
  polling.

## Quick start

1. Install `allaymcp-<version>.jar` (from Releases or `mod/build/libs`) in your NeoForge 1.21.1 instance.
2. Start the game once. The client bridge listens on `ws://127.0.0.1:25580/allay` and writes its token to
   `<game dir>/config/allaymcp/client-token.txt`.
3. Build and register the MCP server:
   ```bash
   cd mcp && npm ci && npm run build
   claude mcp add allay -e ALLAY_TOKEN_FILE="<game dir>/config/allaymcp/client-token.txt" -- node "$PWD/dist/index.js"
   ```
4. Join a world and ask your agent to call `allay_status`.

### Connecting to a dedicated server bridge

Install the mod on the server. On first start it writes `config/allaymcp/tokens.json` with an admin token,
and the bridge listens on `127.0.0.1:25581`. To use several bridges, create an `allay.config.json`:

```json
{
  "endpoints": [
    { "name": "client", "url": "ws://127.0.0.1:25580/allay", "tokenFile": "~/.minecraft/config/allaymcp/client-token.txt" },
    { "name": "server", "url": "ws://127.0.0.1:25581/allay", "token": "<token from tokens.json>" }
  ]
}
```

Point `ALLAY_CONFIG` at it, or keep it in the working directory.

## Machine adapters

`menu_get` and `world_inspect` work on any machine, but a mod's raw numbers ("data[2] = 120") carry no names.
An adapter is a small JSON file that names them. Allay ships adapters for vanilla furnaces and the brewing
stand. Put your own in `config/allaymcp/adapters/*.json`, then run `adapters_list` with `reload: true`:

```json
{
  "id": "techmod:crusher",
  "blocks": ["techmod:crusher", "techmod:crusher_mk2"],
  "menus": ["techmod:crusher"],
  "slots": {"0": "input", "1": "output"},
  "data": {"0": "progress", "1": "energy"},
  "nbt": {"energy_fe": "Energy.stored", "first_input": "Items[0].id"},
  "notes": "Crushes one ore into two dusts. Needs 20 FE/t."
}
```

Patterns may end in `:*` to match a whole namespace. A file may contain one adapter or an array of them.

## Security & fair play

* Bridges bind to localhost by default and require a bearer token. Scopes are `read`, `act`, `build`,
  `bot` and `admin`. Every action is audit-logged.
* Chat from other players reaches the agent marked as untrusted.
* Many public servers forbid bots and automation. Only use action scopes where the server owner allows it.

## Repository layout

| Path | What |
|---|---|
| `mod/` | NeoForge mod (Gradle, Java 21) |
| `mcp/` | MCP server (TypeScript) |
| `docs/protocol.md` | Bridge protocol |
| `CLAUDE.md` | Architecture, rules and commands for contributors (human or AI) |

## Roadmap

- [x] Protocol, MCP server with dynamic tools, crafting planner
- [x] Core bridge: auth, JSON-RPC, main-thread executor, read methods
- [x] Actions: pathfinding, mining, placing, menus, crafting, keys, virtual screen (client and bots)
- [x] Bot players on the server bridge
- [x] Server mode: capability/NBT introspection, client↔server tunnel, admin commands
- [x] Universal layer: capability enumeration, guide books/quests, data-driven adapters
- [ ] CC:Tweaked: read and type into computer terminals
- [x] Agent helpers: blueprints with orientation matching, summaries, events, end-to-end MCP test

## License

MIT. See [LICENSE](LICENSE).

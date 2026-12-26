# Allay

**Let AI agents play modded Minecraft.** Allay is a NeoForge 1.21.1 mod plus an
[MCP](https://modelcontextprotocol.io) server. Agents such as Claude observe and act in the world through
structured data: blocks, machines, inventories, recipes, GUIs and guide books. Screenshots are only a
fallback, for what the data cannot describe.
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
* **Fights at game speed.** An agent thinks far too slowly to fight blow by blow, so it picks the tactic and the mod fights
  it out every tick: spacing, timed hits, shield, dodging, aimed shots, healing, retreat. Works with modded weapons and bosses,
  against other players, and as a guard that defends the agent while it works. See [Combat](#combat).
* **Agent helpers.** A deterministic crafting planner, summarised area views, pathfinding, and event
  polling.

## Tools

Tools are generated from the mod's own method list (`rpc.describe`), so the set grows with the mod. MCP tool
names use `_` instead of `.`.

| Group | Tools | What for |
|---|---|---|
| Orientation | `player_state`, `player_inventory`, `world_summary`, `world_info` | Where am I, what do I have, what is around |
| World | `world_block`, `world_find`, `world_scan`, `world_entities` | Blocks, ores and entities, with volume caps; unloaded chunks are never loaded |
| Machines | `world_inspect`, `world_containers`, `entity_inspect` | Items, fluids, energy and NBT of any modded block, through capabilities (needs the server side) |
| Knowledge | `knowledge_search`, `knowledge_read`, `recipes_for`, `recipes_uses`, `item_info`, `registry_search`, `registry_tag` | Learn a modpack: guide books, quests, every recipe type (including recipes that make or take fluids), tooltips (including "hold Shift" details) |
| Actions | `action_move_to`, `action_fly_to`, `action_pillar`, `action_dig_down`, `action_mine`, `action_mine_many`, `action_place`, `action_use_block`, `action_use_item`, `action_attack`, `action_interact_entity`, `action_collect_items`, `action_stop` | Pathfinding, mining with tool choice, placing and using, all within player reach; using a bucket or tank on a machine reports the fluid moved |
| Combat | `combat_scan`, `combat_fight`, `combat_status`, `combat_adjust`, `combat_retreat`, `combat_guard`, `combat_equip`, `combat_tactics` | Judge a fight, fight it by a tactic, watch and change it while it runs, get away, and be defended while working |
| Menus | `menu_get`, `menu_click`, `menu_transfer`, `menu_button`, `menu_craft`, `menu_close` | Any container GUI by slot, with a machine's energy, fluid and chemical tanks and progress; crafting by item name (choosing the recipe through Polymorph when installed) |
| Screens | `screen_get`, `screen_click`, `screen_type`, `screen_key`, `screen_scroll`, `hud_get`, `keys_list`, `keys_press` | Read and drive any mod GUI or HUD as text and widgets, and trigger mod key bindings |
| Vision fallback | `screen_screenshot`, `screen_pick` | A picture of what the player sees (MCP image), and the block, entity, widget or slot at a point of it |
| Quests | `quests_chapters`, `quests_list`, `quests_get`, `quests_claim`, `quests_submit` | FTB Quests progress: what is done, unlocked and claimable, task progress, claiming rewards (when FTB Quests is installed) |
| Applied Energistics | `ae2_terminal`, `ae2_extract`, `ae2_craft` | What an ME network holds (from the open terminal), taking exact counts out, and autocrafting with the missing ingredients reported; `world_inspect` names the part on each face of a cable bus; `craft_plan use_me_network` counts the open terminal's contents (when AE2 is installed) |
| Immersive Engineering | `ie_multiblocks`, `ie_multiblock` | Every IE multiblock (metal press, crusher, arc furnace ...) as a blueprint for `build_blueprint`, with the block to hit with the hammer |
| Building | `build_blueprint`, `build_verify` | Build structures from a compact blueprint with correct orientation, then check them |
| Bots | `bot_spawn`, `bot_list`, `bot_select`, `bot_despawn` | Server-side players driven by the agent |
| Chat | `chat_inbox`, `chat_send`, `chat_whisper` | Talk to other players: messages addressed to the agent, with the sender's trust level from the config |
| Admin | `admin_command`, `chat_command` | Commands, with vanilla permissions |
| MCP-side | `allay_status`, `allay_events`, `craft_plan`, `allay_call`, `allay_connect` | Connections, event polling, and multi-step crafting plans (machine fluid inputs planned in mB through the machines that make them) |

## Quick start

1. Install `allaymcp-<version>.jar` (from Releases or `mod/build/libs`) in your Minecraft 1.21.1 instance with NeoForge 21.1.262 or newer.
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
An adapter is a small JSON file that names them. Allay ships adapters for vanilla furnaces, the brewing
stand, campfires, the FTB water strainer, the Tempered Glass Jar, and the Immersive Engineering coke oven and alloy kiln. Put your own in `config/allaymcp/adapters/*.json`, then run `adapters_list` with `reload: true`:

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
NBT paths index lists and number arrays (`Items[0]`, `CookingTimes[2]`) or pick the list element with a given key
(`Items[Slot=2].id`). A field may also be `{"path": "CookingTimes[2]", "when": "Items[Slot=2]"}`, shown only while
the `when` path exists.

## Combat

`combat_fight` runs until the fight is over. Without a target it deals with everything hostile nearby; `eids`, `names` (players) and
`types` choose targets. Players who were not named are only fought after they attacked. `combat_guard` does the same on its
own when something attacks, pausing a walk or a mining job and going on with it afterwards.

The agent decides *how* with a tactic, for example for a boss that should be shot until it is weak:

```json
{"style": "ranged", "ranged_weapon": "somemod:fire_staff", "distance": [8, 16], "retreat_below": 0.4,
 "abilities": [{"item": "somemod:heal_charm", "when": {"health_below": 0.5}, "every_s": 20}],
 "phases": [{"when": {"target_health_below": 0.3}, "set": {"style": "melee"}}]}
```

Weapons are ranked by their attributes. One that does something special on right click needs a `weapon_profile` (how to
use it, range, damage); the speed of its projectile is learned from the first shots. Tough fights return a `hurt_log` and the
boss's own state changes, to build the next tactic from. What works can be kept in `config/allaymcp/combat/*.json`:

```json
{"tactics": [{"id": "golem", "match": ["somemod:golem"], "tactic": {"style": "hit_and_run"}}],
 "weapons": [{"items": ["somemod:fire_staff"], "use": "click", "cooldown_ticks": 20, "range": 24, "damage": 8}]}
```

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
- [x] Combat: fights, guard and tactics for mobs, bosses, players and modded weapons
- [x] Bot players on the server bridge
- [x] Server mode: capability/NBT introspection, client↔server tunnel, admin commands
- [x] Universal layer: capability enumeration, guide books/quests, data-driven adapters
- [ ] CC:Tweaked: read and type into computer terminals
- [x] Agent helpers: blueprints with orientation matching, summaries, events, end-to-end MCP test
- [ ] Modpack play-tests, see [docs/playtests](docs/playtests/): FTB OceanBlock 2 (quests verified in game), a
  kitchen-sink pack (AE2, Mekanism, Immersive Engineering), a live multiplayer server

## License

MIT. See [LICENSE](LICENSE).

# Play-test: FTB OceanBlock 2 (2026-12-05)

Goal: drive a real, medium-to-large modpack only through Allay's MCP tools, as an agent would (no screenshots used
for decisions), progress the questline, and fix whatever gets in the way.

## Setup

| | |
|---|---|
| Pack | FTB OceanBlock 2 1.23.0: NeoForge 21.1.265, 314 mods (339 with dependencies), 28 FTB Quests chapters. Also published on CurseForge |
| Why this pack | Smallest current 1.21.1 FTB pack with FTB Quests. FTB Presents Direwolf20 1.21 (321 mods) was tried first but ships no quests |
| Download | FTB's public modpack API (`api.feed-the-beast.com`, as used by FTB's server installer), SHA-1 verified. CurseForge's API needs a key, and its website API refuses scripts |
| Run | `./gradlew runPackClient -PpackDir=<instance>` (dev client inside the pack instance, 6 GB heap) under `xvfb-run`, software rendering |
| Driver | `mcp/scripts/mcp-shell.mjs`: one MCP session through the real stdio server, tools called one at a time |
| World | "Allay", Peaceful, cheats on (only for diagnostics; not used to progress) |

The machine has 14 GB RAM; with the pack loaded about 1 GB stayed free. Loading took about 2 minutes.

## What the agent did

1. Title screen: the pack's FancyMenu title screen has image buttons **without labels**. Clicking the first one
   opened Create New World (found by probing, as an agent would have to).
2. Created a Peaceful world through `screen_click`/`screen_type`. Ctrl+A was ignored (fixed, see below).
3. Spawned in OceanBlock's lobby at y=206. `knowledge_search` found the Welcome quest: "head through the portal
   and choose your starting ship".
4. `world_find` located `ftbteambases:portal` 68 blocks away. The first `action_move_to` (to the top of the portal,
   mid-air) searched 40 000 nodes and failed. Moving to the portal's bottom block worked, crossing the lobby and a
   sunken courtyard.
5. The portal opened FTB Team Bases' "Select a Base" screen. `screen_get` text plus `screen_scroll` listed the
   options. "The Escape Pod" was selected by clicking its row and created with the Create button.
6. Teleported to the new escape pod in the ocean at (2815, 193, 255). `world_summary`, `world_containers` and
   `world_entities` described the pod. `knowledge_read` gave the Getting Started chapter (search the debris, flint
   from crates, water strainer, pebbles ...).
7. Stopped there to fix what the session had exposed. Quest progress: none claimed yet. The first quest asks for
   any wooden slab plus a crafting table.

Screenshots (for people, taken from the virtual display) are in the local play-test folder
`allay-packtest/screenshots/`: the base picker, the selected Escape Pod, the arrival on the pod.

## Problems found, and fixes

| # | Problem | Fix | Verified |
|---|---|---|---|
| 1 | Quest descriptions were missing: FTB Quests now stores them in `quests/lang/en_us.snbt` as string lists, often as JSON text components | Lang lists and JSON text are parsed and flattened | Unit test |
| 2 | `screen_key` with `ctrl: true` did nothing: GUIs read `Screen.hasControlDown()`, not the event flags | `ForcedModifiers` + mixin force shift/ctrl/alt during synthetic keys | Compiled; not yet in game |
| 3 | No way to clear a text field | `screen_type` `replace: true`, returns the new value | Compiled; not yet in game |
| 4 | **Unknown parameters were silently ignored**: `world_find {"block": ...}` (should be `blocks`) returned every block | The dispatcher rejects unknown and missing parameters and lists the valid ones | Unit test + GameTests |
| 5 | `action_move_to` to a mid-air point searched until the node limit | Mid-air targets snap down to the ground below | GameTests (regression only) |
| 6 | Walking into the portal reported "movement got stuck" although a GUI had opened | Moves stop with reason `screen_opened` and the screen title | Compiled; not yet in game |
| 7 | Selection lists (world list, base picker) were one opaque widget: no rows, no selection | `screen_get` lists visible rows: text, `selected`, click point | Compiled; not yet in game |
| 8 | Image buttons without labels gave no hint at all | Unlabeled widgets report class name and tooltip | Compiled; not yet in game |
| 9 | Quest *progress* was invisible: an agent could read quest text but not what is done, unlocked or claimable | New optional `quests.*` methods (chapters, list, get, claim, submit) via the client's synced FTB Quests data, by reflection | Compiled; **not yet in game** |
| 10 | `allay_status` kept reporting `mode: menu` after entering a world | It re-reads `rpc.hello` | MCP tests |

## Still open (not fixed)

* Clicking "Create New World" blocks the game thread during world creation, so that `screen_click` times out after
  30 s even though it worked. Harmless, but confusing for an agent.
* `knowledge_sources` returns about 6 KB for a big pack (one count per mod). It should be summarized.
* FancyMenu buttons are still guesswork when they have neither label nor tooltip.
* Each quest's task items are only listed at the end of a chapter's knowledge document. `quests.list` gives them
  per quest.

## Next steps

1. Relaunch the pack (`./gradlew runPackClient -PpackDir=...`), load the "Allay" world, and verify fixes 2, 3 and 6 to 9
   in game. Especially `quests.list` / `quests.claim` against the Getting Started chapter.
2. Continue the questline: slabs and crafting table → flint from crates → water strainer → pebbles → saplings and dirt
   → furnace and charcoal → wooden sluice. This needs `action_use_block` on modded blocks and `menu_*` on their
   GUIs.

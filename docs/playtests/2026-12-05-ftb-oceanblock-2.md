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

## Session 2: verifying the fixes and progressing

Same instance and world, client relaunched with the fixes from session 1. Screenshots `04-*` onward.

| # | Problem | Fix | Verified |
|---|---|---|---|
| 11 | Every quest showed `available`: the pack uses FTB Quests' `flexible` progression, where `canStartTasks` is true for all quests, so the next step was buried among 59 | Status follows `areDependenciesComplete`; locked quests whose tasks already count get `early_progress: true`. Getting Started now shows 2 open quests instead of 59 | In game |
| 12 | Item tasks that accept "any wooden slab" reported `ftbfiltersystem:smart_filter` | The FTB Filter System expression is read from the item's `ftbfiltersystem:filter` component and reported as `tag` / `item` / `filter` | In game (`tag: minecraft:wooden_slabs`) |
| 13 | **`quests_submit` dropped the connection** ("Failed to encode packet"): FTB's messages must go through Architectury's NetworkManager, not NeoForge's PacketDistributor | Sent through `dev.architectury.networking.NetworkManager.sendToServer` by reflection | In game (submit, claim) |
| 14 | List rows used narration text: every world row read "Selected: Selected Allay, ..." whether selected or not | Rows use the text drawn in the row; narration (unwrapped from "Selected: %s") is the fallback | In game |
| 15 | Clicking Play timed out after 30 s while the world loaded (open item from session 1) | A handler can register an early reply: if the game loop runs inside it (nested ticks, or the game's queued tasks during a blocking wait) the request is answered at once with `busy: true` and the screen it is on. First version queued the check with `Minecraft.execute`, which runs inline on the game thread, so every click answered early; now `Minecraft.tell` | In game (4.6 s instead of a 30 s timeout) + unit tests |
| 16 | No way to open the pause menu (Escape is not a key mapping, and `screen_key` needed an open screen) | `screen_key` escape with no screen open pauses the game | In game (Save and Quit) |
| 17 | `knowledge_sources` was 6 KB | Books and quest files by name, lang folded into one line; `detail=true` for everything | Compiled |
| 18 | `screen_get` calls a widget's index `i`, `screen_click` wants `widget`: the first click used `index` | Descriptions say so (the strict parameter check caught it at once, with the valid names) | n/a |
| 19 | Choice rewards (pick one of four rations) could not be claimed, so the quest stayed `claimable` forever | `quests_get` lists the options, `quests_claim` takes `choice` | In game |
| 20 | Sign text was only reachable as raw NBT JSON | `world_block` shows `sign_front` / `sign_back` (untrusted) | Compiled |
| 21 | `world_find` with an unknown tag (`#ftbstuff:barrels`) silently found nothing | Unknown block/item tags are rejected | Compiled |
| 22 | `action_move_to` could not get from the water onto a raft: the pathfinder only stepped up one block | Swimmers at the surface climb onto low ledges (top at most half a block above the water's top block, as vanilla swim physics allow). A full block one above the water is not climbable, and a GameTest showed it | GameTest + in game |
| 23 | **The agent drowned**: a failed move left it under a raft, and an idle player sinks. Drowning showed only as 50 `damage` events, visible only to an agent that polls | Moves that end (or fail) under water say `underwater`, `air` and a warning; the client emits `low_air`; the MCP server appends one `ALERT` line about damage, low air or death to the next tool result; an idle client actor treads water (holds jump; never while a person presses movement keys) | In game |
| 24 | A swim up to the surface stopped one block short: a waypoint counted as reached with the feet 0.98 below it | Waypoints are not reached while the feet are more than 0.4 below them | In game |
| 25 | `action_mine` collected a drop from the hole it had made and fell into the water | Mining never stands on the block it breaks when nothing solid is under it | Compiled |
| 26 | **A mine picked a standing spot under the raft deck**: breaking under water while floating is 25x slower; 77 s and 126 damage | Reach spots prefer being fully out of water (fallback: any), a mine that starts in reach in water looks for a dry spot first, and every task but a move stops with reason `low_air` below a quarter of the air | In game: the guard stopped a mine and a pickup at 75/300 air; crates broken from the deck in 77-94 ticks |
| 27 | `craft_plan` for a crafting table chose Crafting On A Stick's uncraft recipe (a cycle) and reported it missing. Planks came from signs, logs from Chipped variants or Mystical Agriculture essence | Ingredient options never include the item being made or an ancestor (Chipped's "log from chipped log" lists the log itself); a block is gathered (`reason: gather`) when every recipe is unresolvable or only trades it 1:1. Now: gather 1 spruce log, planks, table | Unit tests + in game |
| 29 | `menu_craft` for a crafting table reported a **spruce pressure plate**: the client took the result while it still showed the interim output of two planks | The result is taken only once the slot shows the recipe's output; the diff waits for the server's updates | GameTests |
| 30 | `craft_plan` for flint went through two Mystical Agriculture machines. In this pack flint comes from crate loot (KubeJS), which no recipe shows | Each modded machine weighs like 20 items when choosing recipes; plans list their `machines` with a hint to gather common drops | In game |
| 31 | Long swims ran a block under the surface and out of air | Water nodes with the head under water cost twice as much | In game (two 86-block swims, air never dropped) |
| 32 | String comes from banners broken with flint shears (a KubeJS drop), but `action_mine` picks its own tool and reported `tool: hand` while holding the shears | `action_mine` takes `tool`; the report names the item really in hand | In game (8 more string) |
| 33 | `action_place` failed with `inside_player` when a pickup left the body overlapping the spot (also a flaky GameTest) | Steps back once (two blocks sideways) and places | GameTests x3 |
| 34 | Mining from the water drifted out of reach mid-break (`out_of_reach` on 2 of 6 banners) | A mine treads water while breaking from the water | Compiled |
| 35 | `or(item(a)item(b))` filters (spruce or bamboo strainer) came back raw | Reported as an `items` list | In game |
| 36 | **`action_mine` hung until its 90 s timeout** with the Barrel Smasher in hand. The smasher's break speed is negative on anything but barrels, so the expected break time was infinite and a time-based stall check never fired. Found by printing the client's break progress: 0, -1.03, -1.93 ... | Actors report break progress (the client through an accessor mixin on `MultiPlayerGameMode`). A mine fails over when progress makes no new high for 5 s, or at once when the held item cannot break the block: it switches to an empty slot or any item that breaks like a hand, then gives up with `not_breaking` | In game (switched to the quest book, plank broken in 126 ticks) |
| 37 | `menu_craft` stopped at 2 of 4 bamboo sticks (and at 2 of 3 cloth meshes) and reported one stick fewer than it made | Both read the client inventory before the server's updates arrived: a batch looks again for a few ticks before stopping short, and the report waits until the counts are stable | In game (19 of 19 cobblestone) |
| 38 | `craft_plan` for the strainer asked for a spruce log although 8 bamboo in the inventory make the sticks | Open | |
| 39 | `knowledge_search` returns the same guide page once per language (`_en_us/`, `_fr_fr/`, base) | Open | |
| 40 | The water strainer sat on top of the water and made nothing: it only works while waterlogged, which nothing in the game says (found in its bytecode) | Built-in adapter for FTB's strainers whose note says so (`world_inspect`/`menu_get`) | In game |
| 41 | Emptying a 27-slot strainer and clearing a full inventory took one `menu_transfer` per stack | `menu_take_all` (optionally only some items) and `menu_store` (stacks matching specs into the open container) | In game (9 and 15 stacks in one call) |
| 42 | **Hammering gravel gave sand, never the dirt the quest asks for.** FTB Stuff's `dev_test_*` recipes are enabled when `FMLLoader.isProduction()` is false, and `runPackClient` is a development launch | The test instance gets a KubeJS script removing `dev_test` recipes; CLAUDE.md warns about dev launches | In game (gravel → dirt) |
| 43 | Drops that fell into deep water sank for a few seconds (to y=180) and collect reported nothing; they float back up later | Collect remembers what it saw and lists drops that left its area as `drops_lost` with positions | In game |
| 44 | Growing a tree takes dozens of crouches with a hoe (SquatGrow), one `keys_press` each, and SquatGrow's toggle ignored `keys_press` entirely: it listens to raw key events | `keys_press` takes `times`; keyboard bindings go through the game's key handler like a real key | In game (toggle message, two trees grown) |
| 45 | `player_state` had no crouch state, so a crouch could not be verified | `crouching: true` | In game |
| 46 | `world_block` said `light: 15` at midnight: the client level computes its sky darkness once, when it loads | Light is computed with the current darkness | In game (light 1 at dusk) |
| 47 | **`menu_craft` reported a compressed cobblestone that was never made**: with a full inventory the shift-click on the result does nothing, and the grid's items were dropped when the world closed | Checks for room first, returns the grid and fails with `inventory_full` | GameTest + in game |
| 48 | With a full inventory, collect walked onto logs it could not pick up and called them unreachable or lost; it also picked up the junk the agent had just dropped instead of the logs | Collect skips items that do not fit and reports `inventory_full`; `action_collect_items` takes an `items` filter | In game |
| 49 | A quest with all tasks done showed `in_progress` (it completes only once its dependencies do) | `waiting_for_dependencies: true` | Compiled |
| 50 | Quest descriptions showed a raw `@pagebreak` | Dropped like `{@pagebreak}` | In game |
| 51 | SquatGrow (mod behaviour): only blocks within one block up or down of the feet grow, and after a world load squatting does nothing until the toggle is pressed off and on | Not Allay's; an agent has to know | n/a |
| 52 | Filling a bowl needs a clear ray to a water source; `looking_at` ignores fluids, so a miss looks like nothing at all. Water bowls do not stack, so each pour leaves an empty bowl selected | `player_state` adds `looking_at_fluid` (id, pos, source) | In game |
| 54 | `craft_plan` for cast iron proposed converting Nautec's cast iron (no recipe), then "gather a cast iron block", never the campfire: only 3 recipes were tried per item, ranked so one-ingredient conversions came first, and an unknown item weighed as little as a block | Storage blocks of the item being made are not gatherable; 8 and 6 tries at the first two levels; missing items the player holds weigh 0.1, unknown ones without a recipe 10 | Unit test + in game (chunks → nuggets → ingot → campfire) |
| 55 | `menu_store` would not put charcoal into a furnace's fuel slot: the pack smelts charcoal into graphite, and vanilla's shift-click sends anything smeltable to the input slot only | Furnace adapter note says so and points to `menu_transfer` to slot 1 | n/a (vanilla behaviour) |
| 56 | A hammered drop two blocks away was "unreachable": the deck is fenced by the wreck's campfires, which the pathfinder avoided although they are unlit and harmless | Only lit campfires count as hazards | In game |
| 57 | **In singleplayer, `actor` was silently ignored**: a bot spawned with `bot_spawn` could not be driven, and `chat_send` with `actor: Alex` spoke as the local player while reporting success | A call naming a bot runs as that bot on the integrated server; an unknown name is an error | In game |
| 58 | In singleplayer, server-side events (a bot's finished task, messages to a bot) never reached the agent: the server bridge has no WebSocket there | The client bridge relays them | In game |
| 59 | (Request) Structured data cannot show everything: custom-rendered machines, GUIs without widgets, the look of a build | `screen_screenshot` (MCP image, optional grid) and `screen_pick` (pixel → block/entity/fluid or widget/slot) | In game (chest, iron chest, dirt and sky picked right; slots and a sidebar button in a GUI) |
| 60 | (Request) In multiplayer the agent could not tell who said what to whom, and every message looked the same | `chat_inbox` and the `MESSAGES` line: sender, whisper/mention, `sender_trust` from config lists the agent cannot edit; `chat_whisper`; instructions to take up only trusted, fitting requests | In game with bots + GameTest |
| 61 | Nothing could build upward: the tree's logs and a dropped log on the wreck's upper deck were unreachable, although `action_move_to` itself suggested "build up" | `action_pillar` jumps and places blocks underfoot (dirt/cobblestone by default), centres on the block first, stops at a ceiling and names it | GameTest + in game (up 4 blocks through the deck, 10 logs) |
| 62 | A full block on a slab-height deck cannot be stepped onto (1.5 blocks), and pillaring from a slab is impossible, for agents as for players | `action_pillar` says so; swap the deck slab for a full block first | n/a |
| 63 | `action_mine` on dirt picked the FTB stone hammer as the best tool, and the hammer turned the dirt into sand | Automatic tool choice skips hammers (any `#…:hammers` tag) unless nothing else is right; then the result says the drops may differ. Naming the hammer (`tool`) still uses it | In game (dirt stays dirt) |
| 64 | `menu_craft item=campfire` without sticks blamed `ftb:campfire_with_straw`: among recipes that can't be made, it picked the first | Prefers the recipe whose ingredients the inventory covers best, so the error names the recipe the agent meant | In game |
| 65 | Nothing showed what lay on a campfire or how far it had cooked: a campfire has no menu and no item capability, so the agent needed a screenshot or raw NBT | Built-in campfire adapter: `item_N`, `cook_progress_N`/`cook_total_N`, empty positions left out. The adapter format gained `Items[Slot=2]` selectors, number-array indexes and `when` conditions | Unit test + in game |
| 66 | The cooked cast iron ingot popped off the campfire and floated 9 blocks away under water; only a wide `world_entities` found it | The campfire adapter's notes warn that results pop out as drops | In game |
| 67 | Handing items to a player meant finding the slot and calling `action_drop` once per item. Thrown items fly about 2 blocks, so the first tries missed Alex or fell into the sea | `action_drop item=… count=…` drops from anywhere in the inventory and reports `short_by`; the description says to look at the player from close by | In game |
| 68 | In singleplayer the agent's own whisper to a bot came back to it as a MESSAGES alert (`chat_to_bot` relayed from the integrated server) | The relay skips `chat_to_bot` events sent by the local player | In game |
| 69 | (Agent mistake) I placed dirt "at" a position, got `occupied by ironchest:iron_chest`, and still ran `action_mine` on it: the chest broke (it was empty). Agents chain calls; a refused place should stop the chain | Not changed: a client cannot see a chest's contents to warn about it. Check results before chaining destructive steps | n/a |
| 70 | `menu_craft` failed with "not enough ingredients" and no hint (the dripper needs 3 sticks; I had 2 and had skipped the planner's stick step) | The error lists what one craft still lacks: `missing {"minecraft:stick (or similar)": 1}` | In game |
| 71 | `quests_claim all` right after the clay arrived claimed nothing, though `quests_get` said claimable a second later: the server checks item tasks with a delay | An empty claim says to try again in a second or two | In game |
| 72 | **Movement on slabs and campfires only worked by luck**: a waypoint counted as reached only with the feet less than 0.4 below its block, but on a slab they sit 0.5 below and on a campfire 0.56. Moves "arrived" in mid-air (y 193.61 over a deck at 192.5), and boxed in on a campfire by a wall, the agent got stuck again and again. The pathfinder also planned a jump from the campfire onto a full block 1.56 higher | Waypoints and arrival use the floor height (collision top of the block below). Step-ups need a rise of at most 1.2. Arrival waits for landing. Stuck errors name the waypoint (`next_waypoint`), which is what found the bad step-up | GameTest (slab beside a tower) + in game |
| 73 | `readsBlocksAreasAndRegistries` GameTest failed now and then waiting for `world.block` | The test client queued sends that raced; `WebSocket.sendText` allows one outstanding send, and the loser vanished. Sends are now chained | 3 clean runs |
| 74 | Campfire results pop out with random velocity: 2 of 4 tempered glass bounced into the sea and drifted away | Not changed (vanilla behaviour). The adapter notes say so; use the furnace when the campfire is near water | n/a |
| 75 | Smelting Upgrades stayed "in progress" after the Cast Iron Furnace: the quest says "either a cast iron furnace or a Jumbo Furnace", but `quests_get` showed three plain tasks, so it looked like 27 furnaces were also required | Tasks that don't hold the quest back are marked `optional: true`. Here both furnace tasks are optional and only the Checkmark is required (`quests_submit`) | In game |
| 76 | `recipes_uses` on an iron cluster did not find the Tempered Glass Jar's recipe, so the agent could not learn how the jar works: FTB Stuff lists its inputs as `{"tag": "c:raw_materials/iron", "count": 1}` in its own fields | The recipe index expands item tags under input keys; such recipes list `inputs` | In game |
| 77 | Hammer recipes reported 1 gravel for a compressed cobblestone; the recipe's own `results` say 9 | Result counts are read from the recipe's output fields | Unit test + in game |
| 78 | After hammering, mining dirt without naming a tool kept the hammer in hand (no tool beats a hand on dirt), which crushed the dirt into sand | A held hammer is swapped for something harmless when no tool is better | In game (a plank mined with pebbles in hand) |
| 79 | `action_mine` reported `inventory_change: {}` although the drop arrived a moment later. Another drop fell through a gap in the deck and sank, unreported | Mining waits up to a second for the pickup, and says when nothing arrived (drop fell through a gap or into water) | In game |
| 80 | **Every move failed `stuck` while pressed against a fence post**: the body's centre lay in the fence's cell, so the post became the first waypoint | Paths start from a standable cell the body overlaps; "standing on" a block needs the feet to rest on its collision, not beside it | GameTest (fails without the fix) + in game |
| 81 | 9 gravel left on the deck while I ran GameTests despawned (items last 5 minutes) | Agent lesson: collect right away | n/a |
| 82 | The jar needs its "Mix" button pressed once per cluster, and its results pop out as drops; one ingot sank 15 blocks and floated back up | Built-in jar adapter (`process_ticks`, `ticks_left`) with notes on Mix, heat and drops | In game |
| 83 | The iron sluice could not be placed facing the chest: `action_place` aims at the clicked face, so the facing was whatever that view gave | `action_place state={"facing": "west"}` chooses face and look direction from the block's own placement logic (as blueprints did) | In game |
| 84 | Right after joining, `action_mine` failed `already_air` on a block that was there: the chunk had not arrived, and the client reads missing chunks as air | Mine, place and use_block fail with `not_loaded` instead; the relaunch script waits for a known block | In game |
| 53 | `action_place` once failed with `no_support` on top of a closed trapdoor right after a world load; the same call worked later | Not reproduced | |
| 28 | `action_use_item` holds for 40 ticks by default; Simple Tomb's grave key needs 86 to teleport | None needed: `hold_ticks` exists. Found by reading the item's code, which an agent can't do | n/a |

### Gameplay so far

Claimed The Crash (commlink, maps, a choice of rations) and ticked Crushing Depths. Swam to a raft of debris 93 blocks
north, broke a crate (bamboo, an enchanted book) and a small crate (gravel). Drowned under the raft (fix 23), respawned
in the lobby, walked back through the portal, teleported to the grave with Simple Tomb's key and recovered everything.
Salvaged the raft's slabs (Wooden Slab task done: the slab counts for `tag: minecraft:wooden_slabs`) and planks for a
crafting table (FTB adds 2 slabs → 1 plank). Crafted the table (Search For Supplies claimed). Eleven gravel breaks gave
no flint: the pack's KubeJS loot moves flint to crates and barrels. Swam to a second raft 90 blocks away, broke two crates
(sticks, sushi, 6 flint), crafted Flint Shears (An Unexpected Savior claimed: a Barrel Smasher) and cut banners for
string (6 of 12 for By The Threads; some drops fell into the sea). After a restart, `tool: flint_shears` cut the rest
(14 string, quest claimed). The flint was a one-time reward: KubeJS gives 6 flint for the first metal barrel and 8 bamboo
for the first wooden crate (player stages), on top of barrel loot.

Smashed this raft's two barrels with the Barrel Smasher (heart canister, hamburger, experience bottles, a jar), took its
planks (the smasher bug, #36), made sticks from bamboo and planks, placed a crafting table on the deck, crafted three
cloth meshes and a Spruce Water Strainer and set it on the water beside the deck (Sifting Through The Waters claimed:
13 elder guardian rolls).

Made a stone hammer from strainer pebbles and deck slabs (Smashing Rocks, Pieces of Hope), hammered gravel to
dirt and sand to dust (More Smashing, after removing the dev recipes), compressed cobblestone (I Guess This Works?),
crafted a stone hoe and grew two oak trees with SquatGrow on dirt set into the deck (A Floating Tree), smelted charcoal
(Furnace), stored the inventory clutter in a chest, cut 25 more string from the first raft's banners, made a cloth mesh,
an oak sluice and bowls, and ran gravel through the sluice with water from bowls into an iron chest at its funnel: copper,
tin, lead, osmium and an iron chunk (The Game Changer, A Place To Flow, Sluicing For Life).

Screenshots `04`–`09`: world list, back on the pod, the disconnect from `quests_submit`, the debris crate under water,
the death screen, standing on the raft. `10`–`13`: the pressure plate, the second raft, the strainer crafted and placed. `14`–`23`: drops on the
roof, the stone hammer, crouching, the grown tree, the first raft again, the sluice and the iron chunk.

### Session 3: A Slow Burn, chat and vision

The sluice gave 19 iron chunks from 42 gravel. They smelted into nuggets, and two crafts made 2 iron ingots. The logs
the campfire needed were above the wreck's upper deck, out of reach, so `action_pillar` was added (#61): two
blocks to reach the deck slab, mine the slab, two more blocks, then `action_mine_many` took 10 oak logs from the
canopy. Getting back down meant mining the pillar out from the top. A crafted campfire started lit (Bonfire Lit). An
iron ingot on it cooked in 30 s into a cast iron ingot, which popped off the deck into the sea and was fished back
with `action_collect_items` (#66). A Slow Burn was claimed (iron cluster, XP).

Multiplayer, played with a test bot, Alex, trusted in the client config. Earlier Alex had asked in a whisper for 4
oak logs. That request fits the goal of a friendly co-op base and costs little, so the agent took it up: it dropped
logs toward Alex until Alex held 5, then said so. My first "here are your logs" whisper went out before the logs had
arrived, a lesson for agents: confirm before you report. Alex then asked in a whisper for the cast iron ingot and,
in public chat, for the iron chest's contents. The MESSAGES alert showed both, each marked `[trusted ...]`. The agent
declined both politely: they cost the user's own progress, and trusted means "may be helped", not "must be obeyed".

The screenshot fallback helped twice: once to see the deck layout from above (the pillar, the furnace through the
hole), once to check that the ingot lay on the lit campfire before the adapter existed (#65).

Then Dripper: a dripper over a dirt block with 4 bowls of water made clay within seconds (claimed). Then Tempered Glass:
7 sand smelted into glass, then panes. 4 panes cooked on the campfire, where the adapter showed all four positions'
progress, and 3 more in the furnace. Two campfire results bounced into the sea (#74), so 2 more panes went into the furnace.
7 tempered glass and the cast iron ingot made the Tempered Glass Jar (claimed: iron ingots, a painting, a loot crate).
Chasing the lost glass exposed the slab/campfire movement bug (#72): a screenshot and a block-by-block read of the
deck showed the agent boxed in on an unlit campfire between the tree's dirt and a dripper at head height.

Screenshots `24`–`27`: on the upper deck at night, the cast iron ingot, tempered glass on the campfire, the jar.

Smelting Upgrades: the planner priced the Cast Iron Furnace at 4 cast iron ingots, 4 compressed cobblestone and a
furnace, about 174 stone pebbles. The full water strainer held 256, so it was emptied (it had stopped working). The
pebbles made 44 cobblestone, then the compressed blocks and the furnace. Learning from #74, the agent walled the campfire
on three sides with cobblestone and stood on the fourth: all 4 cast iron ingots landed at its feet. With the new
`optional` flags the quest made sense: tick the Checkmark (claimed). The placed Cast Iron Furnace uses the vanilla furnace
menu, so the furnace adapter covers it: `cook_total` 100, twice vanilla speed. It is now smelting the 27 copper chunks.
Screenshots `28`–`29`.

That's A Lot Of Iron (an iron sluice and an iron mesh: 7 ingots and 2 nuggets). The quest text said the jar turns ore
clusters into whole ingots; `recipes_uses` found the jar recipe only after fix #76: a raw iron cluster at a "hot"
source. The lit campfire counts (efficiency 0.5), and 4 iron chunks craft a cluster. So: 256 stone pebbles from the full
strainer, diorite pebbles hammered into cobblestone, 5 compressed cobblestone hammered into 9 gravel each (#77), 45
gravel through the oak sluice for 18 iron chunks, 9 more gravel (the first 9 despawned, #81), 21 chunks into 5 clusters,
plus 2 from the A Slow Burn reward. The jar on the campfire made 7 ingots, one Mix each (#82). Then a cloth mesh, the iron
mesh, a chain, a new oak sluice and the iron sluice (claimed: XP, a loot crate). The iron sluice replaced the oak one,
turned toward the chest with the new `state` option (#83), with the iron mesh in it: 9 gravel gave 6 iron chunks (0.67 a
gravel, against 0.41 in the oak sluice) plus copper, osmium, tin, lead and tiny coal. Screenshot `30`.

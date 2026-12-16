# Play-test: live multiplayer limitations (2026-12-15)

A survival session on the multiplayer server, same kitchen-sink family as
[2026-12-08-kitchen-sink.md](2026-12-08-kitchen-sink.md): Minecraft 1.21.1, NeoForge, Allay 0.1.0,
about 281 mods (FTB Quests, Patchouli, KubeJS, AE2, Mekanism, Immersive Engineering, Botania, and others).
Mode `client_tunnel` (the server also runs Allay). The connected player was played directly: no bots, no
admin commands, no `/give`.

The notes below are Allay failures from that session. Tool-result bodies are not stored in the playing
agent's transcript; the error strings are the ones the client audit log recorded for those calls.
Ordinary Minecraft trouble (a long walk, a flower in the way, running out of a named building block) is
left out.

Play continued after the first quest report. Claimed along the way: bread, an iron bucket, a shield,
the engineer's hammer, and a Botania apothecary. The diamond quest was still open. One shaft on
x=-525, z=861 was dug to about y=50 and then filled with cobblestone (`action.pillar` height 16 builds
up under the feet). A second shaft, around x=-509, z=839, was broken one block at a time down to about
y=1. There is still no flight control; see section 6.

> **Status (2026-12-16, later).** The fixes that sections 8 to 18 call "applied" were never committed: this document arrived
> without them, and no branch holds them. All sections have since been implemented from scratch, some differently, and tested.
> Where a section's "Fix status" and [Resolution](#resolution-2026-12-16) disagree, the Resolution is right.

## 1. Mining the floor of a one-block shaft returns `no_path`

**What the player was trying to do.** Dig straight down toward diamond ore that `world.find` had already
reported in loaded chunks, on the column around x=-525, z=861, from the surface near y=65. They broke
the blocks under their feet. Once the space under the floor was air, the next floor block would not break
with a normal mine call.

**Tool and result.** `action.mine` (`action.mine`), default `approach=true`, `collect=true`, position
-525, 62, 861:

> no path to -525, 62, 861 (no_path); the area may be blocked, unloaded or need mining/bridging

The same call with `approach=false` broke the block. The player then dug that column from y=64 down to
about y=50 as one `action.mine` per block, all with `approach=false`, and later filled the shaft back to
the surface with cobblestone. There is no "dig down N blocks" action, so each block of the shaft was its
own task.

**Why.** `MineTask.tick`, phase `APPROACH`, refuses to break the block the player is standing on when the
block under it is not solid, and walks away first:

```105:109:mod/src/main/java/dev/allay/actor/tasks/MineTask.java
boolean onTopOfIt = p.blockPosition().below().equals(pos) && !dev.allay.actor.PathFinder.solidAt(a.level(), pos.below());
if (!inReach(p, pos) || (approach && !moved && (p.isInWater() || onTopOfIt))) {
    if (!approach) throw RpcException.failed("out_of_reach", "block is out of reach; move closer or pass approach=true");
    if (move == null) move = MoveTask.reach(a, pos);
```

`MoveTask.reach` then rejects every feet position on top of that unsupported block (the comment names a
raft deck or a bridge):

```93:97:mod/src/main/java/dev/allay/actor/tasks/MoveTask.java
// Never stand on the block being mined when it is all that holds us up (a raft deck over water, a bridge).
boolean unsafeTop = !PathFinder.solidAt(a.level(), target.below());
Predicate<BlockPos> inReach = p -> !p.equals(target) && !p.above().equals(target)
        && !(unsafeTop && p.below().equals(target))
```

In a 1×1 shaft the only standable cell is the block itself. `PathFinder.run` empties the open set and
returns `no_path` (`PathFinder`, the `open.isEmpty() ? "no_path" : "search_limit"` line). `MoveTask.plan`
turns that into the generic "blocked, unloaded or need mining/bridging" message, with `reason` `no_path`
in the error data. `approach=false` skips the walk, so the in-reach break proceeds.

**Fix direction.** If the actor is already in reach and standing on the target, look for a standable
neighbour before calling `MoveTask.reach`. When there is none, fail immediately with a reason such as
`would_fall` and a message that this is the floor they are standing on, and that `approach=false` breaks
it and drops them. Keep the raft and bridge behaviour for the case where a safe side exists. Add a column
dig (a height, implemented as in-reach breaks with `approach=false`) so a shaft is one task.
`action.pillar` already builds upward; nothing digs down. Later in the same session the player held FTB
Ultimine with `keys.press` (`key.ftbultimine`, 40 ticks) and kept issuing one `action.mine` per block.
That key is a pack feature, not a dig-down task.

## 2. A buried destination burns the path search, and `mine_many` then gives up

**What the player was trying to do.** Walk to a gravel patch a few blocks away and a few blocks
underground (surface near y=66, gravel around y=61–62) and mine 24 gravel for flint.

**Tool and result.** Three calls in a row:

* `action.move_to` to -515, 61, 841, `range` 3, sprint:

  > no path to -515, 61, 841 (search_limit); the area may be blocked, unloaded or need mining/bridging

* `action.mine_many` with `blocks: ["minecraft:gravel"]`, `count` 24, `radius` 8:

  > gave up after repeated failures: ["no path to -516, 61, 841 (search_limit); ...", ... nine gravel positions at y=61–62, all `search_limit`]

* `action.mine` with `approach=false` on the column they had not reached (-515, 66, 841 and the grass
  under it):

  > block is out of reach; move closer or pass approach=true

They then stood on a column that was in reach and broke grass, dirt, and gravel one block at a time with
`approach=false`, checking dropped items between breaks.

**Why.** `PathFinder` does not break or place blocks (its class comment). `MoveTask.feetTarget` only
raises a solid target by up to two blocks, so a point five blocks underground stays inside solid ground.
`action.move_to` is `MoveTask.near` with the default node cap of 40_000 (`MoveTask` constructors). No
standable feet cell is within range 3 of that buried point, so `PathFinder.run` hits `maxNodes` and
returns `search_limit` instead of stopping as soon as the column is known to be solid.
`MineManyTask.nearest` always takes the closest match by distance, and `MineManyTask.tick` always
constructs `new MineTask(a, next, true, collect)`, so every buried block pays for a full reach search.
After more than eight failures it throws `too_many_failures` and the call mines nothing
(`failures.size() > 8`). `action.mine_many` has no `approach` parameter (`ActionApi` registration).
The out-of-reach text in `MineTask` ("pass approach=true") points back at the pathfinder that just
failed; the actor was simply not next to that column.

**Fix direction.**

* Before A*, if the target column is solid and no standable feet position lies within `range`, fail at
  once with a reason such as `buried`, the first standable block above the target, and
  `nodes_searched: 0`. Do not spend 40_000 nodes on a goal inside the ground.
* In `MineManyTask`, do not spend the next eight attempts on the same buried patch after a `no_path` or
  `search_limit`. Return whatever was mined, the nearest unreachable position, and a note to dig that
  column (or to mine with `approach=false` once the block is in reach). When the next block is already
  in reach, mine it without a search. An `approach` flag on `action.mine_many` would match `action.mine`.
* When `approach` is already false, the out-of-reach message should say to move closer. Suggesting
  `approach=true` sends the agent back to the search that cannot enter solid ground.

## 3. A bare-handed chest click fails when every slot is taken

**What the player was trying to do.** Mining had filled the inventory with cobblestone, gravel, and
lush dirt. Back at the base they went to put those into a chest, and passed `item: "empty"` so whatever
was in the hand would not take the click.

**Tool and result.** `action.use_block` (`action.use_block`) on -505, 67, 838, `item: "empty"`,
`approach=true`:

> no free slot to empty the hand into

They placed one dirt block, called the same `action.use_block` again, and that one opened the chest.
`menu.store` then put the cobblestone, gravel, and lush dirt away.

**Why.** The method text tells the caller to pass `item: "empty"` when a held tool would steal the
click (`ActionApi`, the `action.use_block` description). `UseBlockTask.tick` step 0 treats that as
`EMPTY_HAND` and calls `Inv.emptyHand` before it ever clicks:

```78:79:mod/src/main/java/dev/allay/actor/tasks/UseBlockTask.java
if (item == EMPTY_HAND) {
    if (!Inv.emptyHand(a)) throw RpcException.failed("inventory_full", "no free slot to empty the hand into");
```

`Inv.emptyHand` only selects an empty hotbar slot, or swaps some hotbar stack into an empty slot in
9–35. It does not merge the held stack into a partial stack of the same item, and it does not drop
anything. With every slot occupied the click is refused, reason `inventory_full`. A chest still opens
in the game while the player is holding an item; the empty hand is there for tools that consume the
click (the AE2 network tool named in the method description).

**Fix direction.** If the target block opens a menu whether or not the hand is empty, click it and
report what was `held`, and only clear the hand when the held item is one that would consume the click
(or after the click returns `pass`). In `Inv.emptyHand`, merge the held stack into an existing stack of
the same item before giving up. When there is still nowhere to put it, name the held item and say that
dropping or placing one item frees a slot.

## 4. Placing against a furnace reports success and does not place

**What the player was trying to do.** Craft furnaces (`menu.craft` of `minecraft:furnace`, three times)
and set them down next to the base, then open them.

**Tool and result.** `action.place` of `minecraft:furnace`:

* -510, 66, 838:

  > the block was not placed (interaction result: SUCCESS_NO_ITEM_USED)

* -508, 67, 838 succeeded. The next cell, -509, 67, 838, against that new furnace, failed with the same
  `SUCCESS_NO_ITEM_USED` line. Two other cells in that row then placed, and those furnaces opened.

**Why.** `PlaceTask` clicks a neighbour face and waits 8 ticks for the target cell to change. If it does
not, it throws `not_placed` and quotes the interaction result (`PlaceTask.tick`, the default branch).
`SUCCESS_NO_ITEM_USED` means the click was accepted and the held stack was not used. A furnace (and a
chest) consumes a normal right-click by opening. `PlaceTask` does sneak when the support has a block
entity (`tick` step 0, `getBlockEntity` or `interactive`), but `interactive` only matches a few id
substrings (`door`, `lever`, `button`, `crafting_table`, `gate`, `bed`, `anvil`, `table`) and the sneak
flag is just `AgentInput.shiftKeyDown`. On this server the click still came back as "item not used", and
the cell was unchanged when the 8-tick wait ended.

**Fix direction.** Treat `SUCCESS_NO_ITEM_USED` plus an unchanged cell as "the neighbour used the click".
Retry once with sneak held long enough that the server echoes `isShiftKeyDown` before `useItemOn`, and
prefer a support face that is not a block entity. Put `furnace` (and chest, barrel, machine) in the same
sneak list as `interactive`, or sneak for every support that is not a full plain cube. Include the
clicked block id in the error.

## 5. Picking up drops in a shaft times out with an empty progress line

**What the player was trying to do.** After breaking ore in the second shaft, pick up tin drops.

**Tool and result.** `action.collect_items` with `items: ["tin"]`, `radius` 6, `timeout_s` 8:

> collect timed out after 8s; progress:

The word after `progress:` is empty. An earlier collect with radius 4 and the same 8 second limit
returned ok.

**Why.** `ActionApi` starts a `CollectTask` centred on the player. `CollectTask.tick` walks to each item
with `MoveTask.near` (3_000 nodes). In a one-block shaft that walk is the same search that section 2
describes, so the task is still running when `TaskRunner` hits `timeout_s`. `CollectTask` does not
override `progress()`, and the interface default is `""` (`TaskRunner.Task.progress`), so the timeout
line has nothing after `progress:`.

**Fix direction.** If the item is already inside pickup range, take it without a path search. If the
path fails, record that item as unreachable immediately and finish with `items_left_behind`, the item
id, and the position, instead of burning the whole timeout. Override `progress()` with the item id and
the distance still to walk.

**Follow-up (2026-12-16).** The timeout here was the same deadlock as section 8, not a shaft path
search: a drop whose block cell is already within `MoveTask.near(..., 1.0)` but whose entity is outside
the pickup box makes `CollectTask` re-plan a finished walk every tick until the time limit. A `no_path`
from a shaft search would have been caught and the item skipped at once. The fix in section 8 covers
this case and adds `progress()`.

## 6. No creative-flight interface

**What was asked.** Whether Allay can fly the way a player does after `/fly` or in creative mode
(hold jump to rise, sneak to descend, move in the air).

**What exists.** Nothing that turns flight on, reports it, or flies to a point.

* `player.state` reports `game_mode`, `on_ground`, water, and lava. It never reads
  `Abilities.mayfly` or `Abilities.flying` (`PlayerApi.state`).
* Movement RPCs are `action.move_to`, `action.pillar`, and the approach inside mine and place.
  `PathFinder` only walks, steps, drops, climbs, and swims. `MoveTask.tick` waits to land unless
  `getAbilities().flying` is already true, and even then the path is still a ground path.
* `ClientActor.move` can hold jump and sneak through `AgentInput`. Vanilla will rise or descend with
  those keys only when flight is already on. No task uses that to travel, and no method sets
  `mayfly` or `flying`.
* `chat.command` and `admin.command` can send a command string such as `fly` if the server has that
  command and the actor is allowed to run it. On the client tunnel, `admin.command` always runs with
  the player's own permissions (`AdminApi.command`). Neither command is a flight controller, and
  neither teaches `action.move_to` to leave the ground. `PillarTask` refuses to start while
  `flying` (`not_on_ground`).

**Confirmed in play (2026-12-15).** The connected player could hover and fly on this server; the
permission is the server's. While hovering, `keys_press {"id":"key.sneak","ticks":12}` brought y from
84.18 down to 80.06 in 12 ticks, and after landing `player_state` reported `on_ground: true`.
`player_state` still exposed no `may_fly` or `flying` value, there was no flying move or path, and the
ground `PathFinder` could not descend a 1x1 shaft (section 1). The keys move the player vertically only
because flight was already on; the gap is that Allay neither reports that state nor has an air move to
use it.

**Fix direction.** Report `may_fly` and `flying` from `player.state`. Add an action that, only when
`mayfly` is already true, sets `flying` and moves to a feet position in open air (jump to climb, sneak
to descend, no block breaking). Do not grant `mayfly` from the mod. If a server command is how this
pack enables flight, leave that to `chat.command` and say so in the method text. A ground path must
not be reused for the air move.

## 7. `mcp-shell.mjs` fails to start on Windows: `/C:/...` path

**What the agent was trying to do.** Start the MCP driver on Windows:
`ALLAY_TOKEN_FILE=<instance>/config/allaymcp/client-token.txt node mcp/scripts/mcp-shell.mjs`.

**Tool and result.** The process exited at once with:

> Cannot find module 'C:\C:\<repo>\mcp\dist\index.js'

The main agent patched the script to use `fileURLToPath` and the session started.

**Why.** The shell spawns the MCP server with the path of its own build output:

```34:36:mcp/scripts/mcp-shell.mjs
    new StdioClientTransport({
      command: process.execPath,
      args: [new URL('../dist/index.js', import.meta.url).pathname],
```

On Windows a `file:` URL's `pathname` is `/C:/Users/...`, with a leading slash. Node treats
`/C:/...` as a path rooted on the current drive (`path.resolve` turns it into `C:\C:\...`), so the
spawned `node` cannot find the file. On Linux and macOS the leading slash is correct, which is why
the dev scripts only failed on Windows. `fileURLToPath(new URL(...))` returns `C:\...` on Windows
and the POSIX path elsewhere.

`mcp/scripts/e2e-client.mjs` line 10 had the same `new URL('../dist/index.js', import.meta.url).pathname`
call when spawning the server, so the end-to-end smoke test would fail the same way on Windows.
`mcp/scripts/probe.mjs` and the tests under `mcp/src` and `mcp/test` do not use `import.meta.url`
(a search for `import.meta.url`, `.pathname` and `new URL(` finds only those two scripts).

**Fix direction.** Use `fileURLToPath(new URL('../dist/index.js', import.meta.url))` in both scripts.
Applied to `mcp/scripts/e2e-client.mjs`; `mcp-shell.mjs` was already patched by the main agent.
`npm test` in `mcp/` still passes (35 tests). The scripts are not covered by unit tests.

## 8. `collect_items` times out on a real drop at the edge of the next block

**What the player was trying to do.** Dig toward redstone ore at y=11 in the second shaft and pick up
the drops (`action.collect_items`, `radius` 6). One drop, `minecraft:cobblestone` x2 (entity id 58492),
lay at -508.87, 11, 837.13; the player stood at -508.47, 11, 838.68, 1.61 blocks away (0.40 apart in x,
1.55 in z).

**Tool and result.** `action.collect_items {"radius":6}` returned:

```json
{"done":true,"items_left_behind":1,"note":"ran out of time before picking up everything; action_collect_items picks up the rest"}
```

The cobblestone stayed on the ground. The player then used `action.move_to` to step onto it and picked
it up by hand. A drop in the same situation after an `action.mine` ends the mine result with
`items_left_behind: 1` and the same note, because `MineTask` runs its own `CollectTask` for 120 ticks
in the `COLLECT` phase (`MineTask.java` line 190).

**Why.** Before the fix, `CollectTask.tick` planned the walk to the drop as:

```java
move = MoveTask.near(a, nearest.blockPosition(), 1.0, false, 3_000);
```

`MoveTask.near` measures distance between block cells: its goal is `p.distSqr(t) <= range * range` on
feet positions. The player's cell (-509, 11, 838) and the drop's cell (-509, 11, 837) are distance 1
apart, so with `range` 1.0 the goal is already met on the first tick. `MoveTask.tick` returns done at
once, `CollectTask` sets `move = null`, and the next tick it builds the same already-satisfied `MoveTask`
again. Vanilla pickup does not use block cells: `Player.tick` touches item entities that intersect the
player's bounding box inflated by `(1.0, 0.5, 1.0)`, which reaches about 1.425 blocks horizontally from
the player's centre (0.3 player half-width + 1.0 inflation + 0.125 item half-width). The drop's z
separation of 1.55 exceeded that box's reach, so standing still could never pick it up. The loop reran
until `maxTicks`: 400 ticks (20 s) for `action.collect_items`, 120 ticks (6 s) for the mine's collect
phase. `finish()` then blamed the time budget, although the task was not waiting on anything.

**Fix status.** Applied in `mod/src/main/java/dev/allay/actor/tasks/CollectTask.java` and `MineTask.java`:

* `inPickupRange` tests the same geometry as vanilla (`ItemEntity` box intersects the player box
  inflated by `(1.0, 0.5, 1.0)`). When the nearest drop is already in it, the task stops moving and
  waits for the pickup; a drop still there after 60 ticks is skipped as `not_picked_up` (for example
  one reserved for another player) so the other drops are still collected.
* Otherwise the walk targets the drop's own block cell with no extra range:
  `MoveTask.near(a, nearest.blockPosition(), 0.0, false, 3_000)`. Standing in that cell is within pickup
  reach of every point of the cell. A failed walk (`no_path`) or one that ends out of pickup range
  skips that drop as `out_of_reach` instead of re-planning a no-op walk every tick.
* `finish()` lists the remaining drops in `items_left` (up to five entries of `item`, `count`, `pos`,
  and `why` when skipped); `items_left_behind` is still their count. The note says either that the
  time budget ran out and where the rest lies, or that drops could not be reached. `MineTask` copies
  `items_left` from its collect phase into its result too (`MineTask.java` line 207).
* `progress()` now reports the drop being chased and its distance, so a real timeout no longer prints
  an empty `progress:` (section 5).
* GameTest `botCollectsADropAtTheFarEdgeOfTheNextBlock` added in
  `mod/src/main/java/dev/allay/gametest/ActionGameTests.java` (line 408): the player stands with a drop
  0.50 away in x and 1.55 in z (outside the pickup box), at the far edge of the next block; the old
  code times out with the drop left, the new code collects both cobblestone.

Not yet run in game or under Gradle; see the verification note at the end.

## 9. ALERT reports health against 20 when the maximum health is modded

**What the player was trying to do.** Ordinary play; the ALERT line folds damage events between tool
calls.

**Tool and result.** A tool result carried:

> ALERT since your last call: took 0.5 damage (sourceberry_bush), health now 21.7/20. Details: allay_events.

while `player_state` for the same character reported `health: 21.65` and `max_health: 23.5`. Earlier,
with the vanilla maximum, the same alert read `took 3 damage (arrow), health now 19.8/20`.

**Why.** `Alerts.takeUrgent` formatted the health with a fixed denominator:

```ts
// before the fix, mcp/src/alerts.ts
const hp = this.health !== undefined ? `, health now ${Math.round(this.health * 10) / 10}/20` : "";
```

The damage events from the bridge carried only `amount`, `health` and `source` (the client damage
event in `ClientEvents.java`, and `bot_damage` in `ServerEvents.java` for bots), so the MCP server had
no maximum to use. `player.state` already reported `health` and `max_health` from
`PlayerApi.state`. The one-decimal rounding in the alert was never the issue: 21.65 prints as 21.7
there and as 21.65 in `player.state`.

**Fix status.** Applied on both sides:

* `mod/src/main/java/dev/allay/client/ClientEvents.java` (line 102) adds
  `max_health: Ser.round(p.getMaxHealth())` to the `damage` event; `ServerEvents.java` (line 67) adds
  the same to `bot_damage`. `getMaxHealth()` includes attribute and effect modifiers, the same value
  `player.state` reports.
* `mcp/src/alerts.ts` remembers `max_health` from the damage event and prints `health/max` rounded to
  one decimal (`healthNow`, lines 96–98, called at line 74), and clears the value with the other alert
  state. For an older bridge that omits `max_health`, health above 20 prints without `/20` (section
  11); at or below 20 the `/20` fallback stays.
* Unit tests added in `mcp/test/alerts.test.ts` (`uses the damage event's max_health when the maximum
  is modded`, and the missing-`max_health` case with health 23); the existing test without `max_health`
  and health at or below 20 still checks the `10/20` fallback. `npm test` passes (38 tests after the
  additions in sections 11–12) and `mcp/dist` was rebuilt with the change.

The live server still runs the previously built mod, so the denominator stays 20 there until the mod
is rebuilt and the game restarted; the MCP side is ready for the new event field.

## 10. Modded machine menu: 41-slot player section, partial `menu_store`, silent `menu_transfer`

**What the player was trying to do.** Feed a `mekanism:heat_generator` (opened with `action.use_block`)
from the inventory: charcoal, coal, dark oak planks, oak planks.

**Tools and results.**

* `menu_get` reported type `mekanism:heat_generator`, a machine section at slots 0–3, and a player
  section from `first_slot` 4 to `last_slot` 44 (41 slots, `inv_index` 0–40).
* `menu_store {"items":["charcoal","coal","dark_oak_planks","oak_planks"]}` returned `stored: 2`
  (the oak planks) and `left_in_inventory: 49`; charcoal, coal and dark oak planks stayed in the
  inventory.
* `menu_transfer {"from":7,"to":0}` returned ok and changed nothing (machine slot 0 stayed empty).
* `menu_click {"slot":7,"type":"quick_move"}` moved 17 coal into the machine, and the heat generator
  ran.

**Why.** These are three separate questions.

* *The 41-slot player section is faithful, not an off-by-one.* `MenuInfo` splits the menu into runs of
  slots sharing the same backing `Container`; a run whose container is the player's `Inventory` is
  labelled `player`, and each player slot reports `inv_index = slot.getContainerSlot()` (`MenuInfo.java`
  lines 40–58 and 76). `last_slot` is inclusive: slots 4–44 are 41 slots with `inv_index` 0–40. That
  is what this modded menu contains; it gives the player 41 Inventory-backed slots after its four
  machine slots (a non-standard layout). No Allay code assumes 36 player slots: `menu_store` picks
  slots by container type, `menu_get`, `menu_click` and `menu_transfer` all use the same raw menu slot
  indices, and inventory counts walk the inventory's own size. The slot numbers the agent passed
  addressed the slots the agent saw.
* *`menu_store` storing only the oak planks is the machine's slot rule.* `MenuApi.store` visits the
  menu's player slots in order and shift-clicks every stack matching `items`; the heat generator has a
  single fuel slot. The oak planks went in; the server did not accept the other fuel stacks into that
  slot once it held a different item. The tool reported what happened: `stored: 2`,
  `left_in_inventory: 49`, the `inventory_change` showed only the 2 planks leaving the inventory, and
  the existing note said the container took only part ("full, or it limits what each slot holds"). That
  is mod-side slot behaviour, not an Allay slot-mapping bug.
* *`menu_transfer` with `to` was an Allay defect.* It used to click `from` (pickup), click `to`
  (pickup), click `from` again if the cursor still held something, and return `MenuInfo.describe`
  immediately. Slot 0 refuses coal through its slot rules (`Slot.mayPlace`): either it is not the
  generator's fuel slot, or the generator only lets its own routing place fuel there. The pickup put
  the coal on the cursor, the placement was refused, the cleanup click put the stack back, and the
  menu was unchanged. Because the tool neither checked the destination slot's rules nor waited for the
  server's update, it answered ok with no sign of the no-op. `quick_move` worked because
  `AbstractContainerMenu.quickMoveStack` chooses the machine's accepting slot itself rather than the
  slot the agent named.

**Fix status.** `mod/src/main/java/dev/allay/api/MenuApi.java` `transfer` (with `to`, lines 166–206) now:

* checks `dst.mayPlace(src)` first and fails with `slot_refused` (data: `slot`, `item`) when the
  destination's rules reject the item, and `slot_full` when the slot already holds a full stack of the
  same item; the message points at `menu_click type=quick_move` for menus that route items themselves;
* runs the clicks through `MenuSettleTask`, like the shift-click path, so the result is built after the
  server's slot update; if source and destination are unchanged it fails with `not_moved` instead of
  returning ok;
* keeps the same pickup/count/cleanup clicks and updates the method description with the new errors.

`menu_store` was not changed: its result was accurate and the partial fill was the machine's rule.
Not run in game yet; see the verification note.

## 11. ALERT line before the JSON body, and `23/20` with an old bridge

**What the player was trying to do.** Ordinary play on the live server, with tool results parsed as
JSON. After damage between two calls, the next raw tool response looked like this to the caller (the
caller now strips lines starting with `ALERT`, `NOTE` or `WARN`):

> ALERT since your last call: took 1.6 damage (sourceberry_bush x3), health now 23/20. Details:
> allay_events.

followed by the JSON body, while `player_state` reported `max_health: 23.5`.

**Why.**

* *Order.* `ok()` makes one text block with the JSON (`mcp/src/tools.ts`). The MCP server appended the
  alert as a second text content block after it (`mcp/src/server.ts`, `result.content.push(...)`).
  MCP keeps `content` blocks in order, and `mcp/scripts/mcp-shell.mjs` joins them with `\n`, so the
  JSON comes first there; but a caller that flattens separate content blocks in another order can
  still see the alert line first. Keeping the alert in its own block leaves the order to the caller.
* *Denominator.* The damage events from the live server's mod build carried only `amount`, `health`
  and `source`; `max_health` was added to `ClientEvents.java` and `ServerEvents.java` in the working
  tree for section 9, which the live server does not run yet. `mcp/src/alerts.ts` then used the
  hardcoded fallback `20`, printing an impossible `23/20` for a character with 23.5 maximum health.

**Fix status.**

* `mcp/src/tools.ts` (`withAlert`, line 118) appends the alert to the result's last text block after
  its JSON or error body, and `mcp/src/server.ts` (line 61) calls it instead of pushing a separate
  block. The body is now always the start of the text; screenshots keep the image block followed by
  the text block with its alert. `mcp/test/tools.test.ts` checks both. A caller still needs to strip
  the trailing `ALERT` line to call `JSON.parse` on a whole result; the text no longer starts with it.
* `mcp/src/alerts.ts` (`healthNow`, line 96) prints `health/max` when `max_health` is present. With an
  older bridge that omits it, health above 20 prints `health now 23 (maximum not reported)` instead of
  an impossible `/20`; at or below 20 the `/20` fallback stays. Tested in `mcp/test/alerts.test.ts`.
* Rebuilding the mod restores the real denominator (`23/23.5`). The MCP process that played this
  session was started before `mcp/dist` was rebuilt and still runs old code; it needs a restart.

## 12. `menu_transfer` reported success while the server refused the placement

**What the player was trying to do.** Feed osmium into a `mekanism:metallurgic_infuser` menu (slots
0–5). `menu_transfer {"from": <inventory slot>, "to": 0, "count": 3}` returned an ordinary menu
snapshot with no error, but the osmium stayed at 28 in the source slot. The same happened for slots
1 and 2; slot 3, the real input slot, accepted it.

**Why.** The earlier `slot_refused` / `not_moved` fix was not enough against a server-side refusal,
for three reasons:

* *The client predicts the clicks.* `Slot.mayPlace` on the client passed for slots 0–2, so the
  precheck passed. The pickup moved the stack to the client-side cursor, the three right-clicks put
  three items in the destination in the client menu, and the cleanup click put the rest back. The
  client showed source 25, destination 3, inventory count −3 (`MultiPlayerGameMode` sends the clicks
  in `ServerboundContainerClickPacket`; `handleInventoryMouseClick`).
* *The server corrects one round trip later.* Vanilla `ServerGamePacketListenerImpl.handleContainerClick`
  runs the real `menu.clicked` (the slot rejects the placement, so the server's carried stack stays
  full), copies the packet's predicted `changedSlots` and carried stack into its remote snapshots,
  then `broadcastChanges()` sends a correction packet for every slot whose actual state differs.
  Those corrections arrive after the network round trip and a server tick.
* *The old settle window was shorter than that round trip.* `MenuSettleTask` watched only
  `Inv.counts(player)` (which changed at the click because items left the inventory) and reported
  after `STABLE = 3` unchanged ticks, about 150 ms after the click. On the live server the
  correction arrived later, so `report` ran while the client still showed the optimistic prediction
  (source 25, destination 3) and returned that snapshot. `MenuInfo.describe(p, false)` leaves
  `slots: []`, so the caller could not see that the destination was empty. The later correction
  silently put the 28 osmium back. In the whole-stack branch (`count >= have`) the old code also
  skipped the final cleanup click when the client prediction left the cursor empty, so a refused
  whole-stack transfer could leave the stack on the server-side cursor until the next sync.

**Fix status.**

* `Actor.serverAnswerTicks()` (default 0, `Actor.java` line 98) and `ClientActor` (line 230) report
  the client's measured latency from `PlayerInfo.getLatency()` in ticks (`ceil(ms / 50)`).
* `MenuSettleTask` (`MenuSettleTask.java` lines 26–67) now snapshots every menu slot and the carried
  stack, not only inventory counts, so both the client prediction and the server's correction reset
  the change timer. It reports only after the menu stayed unchanged for `STABLE (5) + latency ticks
  + 2` ticks (minimum 7 ticks, about 350 ms, plus the measured round trip), with a longer quiet wait
  for server-only moves (`max(20, latency + 12)`) and a hard cap so a machine that keeps changing
  slots cannot hold the task forever.
* `MenuApi.transfer` (`MenuApi.java` lines 186–210) always sends the cleanup pickup click on the
  source slot after the placement clicks, even when the client prediction shows an empty cursor: it
  is a local no-op on an accepted transfer, and on a refused one it returns the still-carried stack
  to the source on the server. The report now requires the source to have lost matching items and
  the destination to have gained them; otherwise it fails with `not_moved`.
* Limitation: the latency is Minecraft's averaged keepalive value (sent about every 15 s), and the +
  2-tick margin is a safety net rather than an acknowledgement; accepted clicks generate no server
  correction packet to wait for. A large latency spike just after a keepalive measurement could still
  beat the wait. Not run in game or under Gradle; compiled with `javac` only, and the live server
  still runs the old mod build.

## 13. `action_pillar` cannot centre the player in flowing water

**What the player was trying to do.** `action_pillar {"height":2,"item":"cobblestone"}` from a
1-deep flowing-water pocket. It failed repeatedly with:

> could not stand in the middle of -510, 10, 826

then `not_centered` (two attempts, at 18:11:42 and 18:11:57). The player had just moved to
(-509, 10, 826), and at the pillar call was back in the pocket cell (-510, 10, 826), pushed back by
the current. The player then placed cobblestone at (-510, 10, 825) to dam the flow and at
(-509, 10, 826) (also a step out of the pocket), mined (-510, 13, 826), and the next `action_pillar`
succeeded at 18:14:03.

**Why.** `PillarTask` centres the player on the feet block before jumping, using
`a.move(forward, 0, false, true, false)` with `sneak = true` for every surface. `AgentInput.tick`
multiplies forward/strafe input by the sneaking speed multiplier (default 0.3), and in water
`LivingEntity.travel` uses water drag 0.8 with movement acceleration `0.02 * input`; the flowing
water's current is added every tick (`Entity.updateFluidHeightAndDoFluidPushing`, flow scaled by
0.014 with a 0.0045 minimum, also damped by 0.8). The sneaking walk's steady velocity is smaller
than or comparable to the current, so the player cannot make headway; the 40-tick timeout then throws
`not_centered`. The current can also push the player off the centre while jumping/placing.

**Fix status.** In `PillarTask.java` (lines 88–108):

* while `p.isInWater()`, centring no longer sneaks and uses a larger forward input (1.0 when more
  than 0.3 off centre, 0.6 inside that); on land the sneaking walk is unchanged;
* the centring timeout in water is 100 ticks instead of 40;
* the `not_centered` error carries `in_water: true` and a note to dam or block the flow, or place a
  solid block to stand on first.

Not run in game or under Gradle; compiled with `javac` only.

## 14. `move_to` from the water pocket: `search_limit` was correct for that state

**What the player was trying to do.** After mining the block at (-509, 10, 826) and falling into the
1-deep water pocket at (-510, 10, 826), `action_move_to {"pos":{"x":-508,"y":12,"z":826},"range":0.3}`
failed with `no path to -508, 12, 826 (search_limit)`, `nodes_searched: 40000`. The same happened for
(-506, 12, 826). A missing upward swim move from the water surface was suspected.

**Why the target was unreachable at that moment.** The audit log order matters:

* At 18:05:41, while the player was above the pocket, `move_to` to (-508, 12, 826) and (-509, 12, 826)
  had both succeeded (the second stood at (-509, 11) on the block at (-509, 10), top y=11). At
  18:05:52 the player mined (-509, 10, 826), the block they stood on; they fell to the floor at y=10.
* At 18:06:10 `action_pillar` at (-510, 10, 826) failed at once with `no room to jump at -510, 10, 826:
  minecraft:stone at -510, 12, 826 is overhead`. The two `move_to` calls at 18:06:11 followed while
  that ceiling block was still there; it was mined only at 18:10:37.
* So the pocket cell (-510, 10, 826) had its floor top at y=10, air at y=11 and the stone ceiling at
  y=12: 2.0 blocks of headroom for a 1.8-block player, so the feet could rise only to about y=10.2.
  East of it, (-509, 10, 826) was now air down to the same floor at y=10, and y=11..13 there were air
  (mined at 15:57, 18:04:29 and 18:05:39). The next column (-508) still had the block at y=11 (never
  mined; top y=12), with y=12 and y=13 mined (18:04:26 and 18:05:37). The goal feet cell (-508, 12)
  on top of it was therefore a 2-block step above the pocket floor once the (-509, 10) block was
  gone; the ceiling at (-510, 12) also capped the feet while the player was still in the pocket cell.
* `PathFinder` models leaving water with the step-up branch (line 121: the height difference is
  ignored when `inWater`, but the destination's feet cell `standable(m.above())` must be free and
  the cell two above the start `passable(p.above(2))`) and the low-ledge branch (line 127: a ledge
  at most half a block above the surface, plus the same headroom check). Neither applied: from
  (-509, 10) the east neighbour's feet cell (-508, 11) is solid, and from the pocket cell the ceiling
  (-510, 12) fails `passable(p.above(2))`.
* The vertical branch (line 145) requires `standableOrSwim(p.above())`. An air cell directly above
  water is deliberately not standable: it has no floor, water or ladder, so a swimmer is not at rest
  there. Making air above water a node would not help the 2-block step; it would let the search put
  feet in mid-air above any water surface. The way out of water is what the step-up and low-ledge
  branches model, within the physical limit checked by `botClimbsOutOfWaterOntoSlab` (a swimmer
  clears a slab at the surface, not a full block).
* After the ceiling was mined at 18:10:37, holding jump took the feet from y=10.2 to y=11.15: 0.15
  above the y=11 water surface, enough for a ledge at the surface but not for the full-block top at
  y=12. The player did not retry `move_to` to (-508, 12, 826); instead they placed cobblestone at
  (-509, 10, 826) at 18:13:30, restoring the 1-block step, and at (-510, 10, 825) at 18:13:44 to dam
  the flow. `move_to` to (-506, 12, 826) then succeeded at 18:14:17.
* `search_limit` rather than `no_path`: the water/cave region reachable from the pocket has more than
  40,000 cells, so A* reached its node cap while the goal was outside the reachable region. This is
  the same fail-slow case as section 2 (an unreachable goal costing the full cap), not a route that
  was found and failed to execute. No PathFinder code was changed for this item; a bounded
  reachability pre-check could report `unreachable` sooner, but the move model itself was right.

## 15. `action_use_block` with a bucket does not pick up or place fluid

**What the player was trying to do.** Fill an empty bucket from a lava source block with
`action_use_block {"pos": <lava source>, "item": "minecraft:bucket"}`. The bucket stayed empty, the
inventory did not change, and the player took burn damage near the lava. The same gap affects placing
water or lava from a filled bucket against a block face.

**Tool and result.** `{"note":"no fluid moved: this block does not take or give fluid through a held
container on this face (try other faces, or pipes), or it is full/empty","result":"pass","block":{"id":"minecraft:lava","state":{"level":"0"}},"held":"minecraft:bucket"}`.
Inventory and fluid totals were unchanged.

**Why.** `UseBlockTask.tick` sent only `a.useItemOn` with a synthetic `BlockHitResult` (`UseBlockTask.java:103`
after the fix). `BucketItem` overrides `Item.use`, not `Item.useOn`; `LiquidBlock` has no `useItemOn` or
`useWithoutItem` handler, so the block click passes, the item's `useOn` passes, and nothing uses the
bucket. Vanilla `Minecraft.startUseItem` falls through to `gameMode.useItem` when `useItemOn` returns
`PASS`; that sends `ServerboundUseItemPacket` and calls `BucketItem.use`, which does its own
point-of-view ray cast (`ClipContext.Fluid.SOURCE_ONLY` for an empty bucket, `Fluid.NONE` for a filled
one). Allay never made that fallback call. The misleading note came from the result branch: `FluidUtil`
recognised the bucket as a fluid container (`heldFluid`), so on no fluid change the task printed the
"this block does not take or give fluid" text instead of reporting that no bucket action ran. The
`action_look_at` + `action_use_item` workaround worked because `action_use_item` enters `Item.use`
directly.

**Fix applied.** `UseBlockTask.tick` now falls back to `a.useItem(InteractionHand.MAIN_HAND)` with the
same look direction when `useItemOn` returns `PASS` and the held item is a fluid container or bucket
(`UseBlockTask.java:100-110`). `heldFluid` also treats any `BucketItem` subclass as a bucket, not only
items with NeoForge's `FluidBucketWrapper` capability (modded buckets can subclass `BucketItem`
without registering the item capability). If the fallback runs and still no fluid moved, the note now
says the container neither picked up nor placed fluid and explains the ray-cast requirement: an empty
bucket must look at a fluid source block (not flowing), a filled bucket at an exposed face with room
beside it (`UseBlockTask.java:133-136`). The cauldron path is unchanged because the cauldron consumes
the `useItemOn` click; the existing `botMovesFluidWithABucket` GameTest exercises only that path.
Source-block pickup and face placement were not run as GameTests (Gradle unavailable); see the fix
verification below.

## 16. Disconnect about a minute after dying on the DeathScreen

**What was observed.** Three or more times in the session the player died, the client showed the
DeathScreen with the Respawn button greyed out, and about a minute later the screen changed to
the DisconnectedScreen showing the generic disconnect text, before any respawn click. Manual recovery was reconnecting
(DisconnectedScreen widget 2 -> JoinMultiplayerScreen widget 3 -> ConnectScreen), clicking Respawn
(widget 0) on the DeathScreen shown after reconnect, and respawning at the bed. `keepInventory` is on.

**What the client log says.** The client debug log has nine `Client disconnected with reason` entries:
one server-shutdown message and eight generic disconnects. The generic text is the installed zh_cn
string for `multiplayer.disconnect.generic`; it is also the fallback `Connection.handleDisconnection`
uses when the channel closed without `DisconnectionDetails`. Vanilla's idle-timeout disconnect sends
`multiplayer.disconnect.idling`, and the keepalive timeout sends `disconnect.timeout`. There are no
`Exception caught in connection` or
`Failed to handle packet` lines around the disconnects. The client log alone therefore does not show
which server-side or network event closed the channel.

**Allay side checked.** The client ticks through `AllayClient.java:32` and
`ClientBridge.tick` (`ClientBridge.java:138-147`), which only drains the main-thread RPC queue, ticks
tasks, calls `ClientActor.idleTick`, `ScreenApi.tick` and `ClientEvents.tick`. `ClientEvents.tick`
(`ClientEvents.java:90-120`) only broadcasts damage, low-air, death and screen events; the
DeathScreen hook only adds a "use screen_get" note. `ClientActor.idleTick`
(`ClientActor.java:105-118`) only treads water. `allaymcp.mixins.json` has no mixin on `Connection`,
keepalive, `DeathScreen` or respawn (only `PlayerListMixin` for server-side bots plus client
screen/GUI/game-mode helpers). No Allay code closes a connection, answers keepalives or clicks
Respawn. The auto-respawn in `AllayBot` (`mod/src/main/java/dev/allay/server/bot/AllayBot.java:52-59`)
is for server-side bots, not the connected client player.

**Vanilla behaviour relevant to the observations.** `DeathScreen.init` disables the buttons and
`DeathScreen.tick` enables them when `delayTicker == 20` (about one second); `ScreenApi.click` refuses
inactive widgets. A screenshot taken right after death naturally shows the greyed button; if it stayed
grey for a whole minute the screen was not ticking (client stall or another mod), which would also be
outside Allay. While dead, the client still runs `LocalPlayer.sendPosition` and sends a position packet
every 20 ticks, and answers keepalives, so the connection is not silent at the packet level. However,
the server idle check (`ServerGamePacketListenerImpl.tick`, the `getPlayerIdleTimeout` block) resets
`lastActionTime` only on action packets, not on movement packets, and a dead player sends no action
packets until respawning. Sitting on the DeathScreen for a minute therefore matches a one-minute
server `player-idle-timeout` (or a comparable server/plugin dead-player kick) expiring about a minute
after the last action before death. The vanilla idle kick would normally carry the idling message, so
the generic logged text means the channel was closed without that packet (network/proxy or a
server-side implementation) or the server sent the generic text; the client cannot tell which. A dead
player also remains dead on the server until `PERFORM_RESPAWN`, so seeing the DeathScreen again after
reconnecting is vanilla, not a fresh death.

**Verdict.** Not an Allay bug; no Allay change. Likely server-side idle timeout or dead-player
handling, or the network path closing the connection. The practical workaround is to click Respawn as
soon as the button enables (about one second after death) instead of waiting on the DeathScreen; a
server admin should check the server log for the kick reason at the disconnect times. If waiting while
dead is intended, the server idle timeout would need to be raised or disabled.

## 17. `action_place` of a multi-block machine reports only `not_placed (FAIL)`

**What the player was trying to do.** Place a Mekanism digital miner on an open grass cell at y=66
with `action_place {"pos": <cell y=66>, "item": "mekanism:digital_miner", "against": "down"}`. Plain
cobblestone placed in the same cell.

**Tool and result.** `Error -32010: the block was not placed (interaction result: FAIL) {"reason":"not_placed"}`.

**Why.** The click prediction in `MultiPlayerGameMode.performUseItemOn` / `ServerPlayerGameMode.useItemOn`
calls the block item's own placement code. The digital miner requires a 3x3x2 bounding region around
the clicked position and every other cell in it must be replaceable; the surrounding cells did not
satisfy that, so the item's `useOn` returned `FAIL` and neither client nor server placed the block.
Allay reported the result faithfully. The same is expected for other blocks with bounding boxes or
special support rules. This is ordinary modded block behaviour, not an Allay bug; the only Allay-side
weakness was the unhelpful error body.

**Improvement applied.** `PlaceTask` now includes detail in the `not_placed` error: `result`, `item`,
`pos`, `target_block`, `support_block`, `face`, `support_pos`, and a `hint` that the block's own
placement rules (for example a bounding box or free space it needs around it) may have refused the
spot and to try another support face or position (`PlaceTask.java:134-146`). The message still starts
with `the block was not placed (interaction result: FAIL)` and `reason` remains `not_placed`.

## 18. `action_place` with `approach: true` fails `inside_player` after stepping aside

**What the player was trying to do.** Place a block at a replaceable cell while standing partly
inside it, with the default `approach: true`. `PlaceTask` ran `aside = MoveTask.reachClear(a, pos)`,
but afterwards the player bounding box still overlapped the target block by about 0.19 blocks, so it
threw `inside_player: the actor is standing in the target position`. The step-aside had also put the
player on a cable (feet y 66 -> 66.69). Moving manually two blocks away and calling `action_place`
with `approach: false` worked.

**Why.** `MoveTask.reachClear` tested its goal against `feetNode()` (a block position) and accepted
`p.getY() > target.getY() || p.getY() + 1 < target.getY()` as alternatives to horizontal clearance.
`MoveTask.feetNode` returns the cell above when the feet stand on a low collision shape (a cable tops
out at 0.69, `MoveTask.java:122-146`). Standing on that low shape made the feet node look like it was
one block above the target, satisfying the vertical clause, while the 0.6-wide player bounding box
still overlapped the target's unit cell. The old `PlaceTask` also tried only one aside move and then
threw when its recheck of `getBoundingBox().intersects(new AABB(pos))` succeeded.

**Fix applied.** `MoveTask.reachClear` now requires horizontal Chebyshev distance of at least two
blocks from the target, plus eye reach, with no vertical shortcut (`MoveTask.java:74-85`). Whenever
the target block is actually in the way of the body, a vertical position cannot clear it; standing
above a full block would not have triggered the inside-player check at all. Two blocks of horizontal
separation keep a 0.3-radius body clear of the unit cell even at a block edge and leave room for a
tick of drift before the click. `PlaceTask.tick` now checks the real bounding box through
`inTheWay(Player)` and retries the step-aside up to two times from where the first attempt ended if
the box still intersects (`PlaceTask.java:85-100`). `PlaceTask.onStop` also stops an active aside
move. If no clear in-reach spot exists the task still fails honestly rather than placing into the
player.

## 19. Note: wind generator energy reaches a digital miner only through its defined ports

Not an Allay bug and no code change. A wind generator placed at y=67 with its three bounding blocks
placed worked, but cables left the digital miner at `energy.stored_fe: 0`. In Mekanism a bounding
block forwards capabilities through `TileEntityBoundingBlock.proxyCapability` ->
`IBoundingBlock.getOffsetCapability`; the digital miner only accepts energy on its master DOWN face
and on the two bounding blocks on its left/right sides (`TileEntityDigitalMiner.notEnergyPort`, with
`MekanismUtils.getLeft(facing)` returning `facing.getClockWise()`). A cable touching a corner or
diagonal bounding block does not charge it. Moving the cable to the side port at (-510, 66, 844),
west of the left bounding block at (-509, 66, 844) with the miner facing north, charged it from 0 to
20000/20000 FE. `world_inspect` showing zero stored energy with full cables was the clue. This is
normal Mekanism port geometry, not an Allay placement or energy bug.

## Seen and not treated as Allay bugs

* `action.place` of a crafting table at -526, 65, 861 returned `position is occupied by biomeswevegone:alpine_bellflower; mine it first`. `PlaceTask` rejects any block for which `canBeReplaced()` is false. The player mined the flower (`allow_no_drop`) and placed the table.
* `action.pillar` with `minecraft:dirt` height 5 returned `ran out of blocks after 1`, and a later `biomeswevegone:lush_dirt` height 4 returned `ran out of blocks after 3`. `PillarTask.slot` only counts the named block; the message matches an inventory that ran out of that item.
* Quest claims, `menu.craft` (bucket, shield, hammer, Botania petal and apothecary), and surface `action.move_to` calls that returned ok.
* About a dozen gravel blocks broken with `action.mine` returned ok and produced no flint. That is the vanilla gravel drop. The misses are the path failures in section 2, which forced those one-block breaks.
* Connection attempts were dropped about a minute after login with the generic disconnect text (see section 16), a few times while the client spent about 3.6 minutes in JEI/recipe startup, before a login held. The stall is in the modpack's client startup, not in an Allay call: Allay's client join work is small (`ClientBridge` starts on `FMLClientSetupEvent`; `KnowledgeApi` builds its index lazily off the main thread with `CompletableFuture.supplyAsync`, and `RecipeIndex` is only invalidated on `RecipesUpdatedEvent`/logout). The server drops the connection when the loading client stops answering keep-alives.
* Standing on a pillar top in an open cave chamber, `action_move_to` to a ledge 3 blocks away failed with `no_path` and `nodes_searched: 1`. The gap cells have air below them, so `PathFinder.standable` is false and a player must bridge; the player bridged with two `action_place` calls and crossed. The error message already mentions mining/bridging; not treated as a bug.
* Mining deepslate with an iron pickaxe took about 40 ticks, normal for the tool and block.

## Fix verification (2026-12-16)

* `mcp/`: `npm test` passes (38 tests, including the modded-max-health alert, the missing-maximum
  fallback and the alert-after-JSON tests); `npm run build` regenerated `mcp/dist` with the alert and
  settle-side changes (`alerts.ts`, `tools.ts`, `server.ts`). The later batch changed no MCP/TypeScript
  source; `npm test` was run again after the Java edits and still passes 38 tests.
* Java: Gradle could not run in this environment (the `gradle-9.2.1` wrapper distribution is not
  cached and its download timed out; `moddev-gradle` 2.0.149 is not cached), so the mod build and the
  GameTests (`botCollectsADropAtTheFarEdgeOfTheNextBlock`, `botClimbsOutOfWaterOntoSlab`,
  `botMovesFluidWithABucket`) were not run. All `mod/src/main/java` sources compile with `javac`
  against the NeoForge 21.1.268 classes and the cached dependencies (JDK 21), including
  `MenuSettleTask`, `MenuApi`, `PillarTask`, `Actor`, `ClientActor`, `UseBlockTask`, `MoveTask` and
  `PlaceTask`. The later batch adds no GameTest for bucket pickup from a source block, bucket
  placement from a full bucket, the new `not_placed` detail fields, or the step-aside retry; those
  fixes are compile-checked only.
* The live server still runs the previously built mod: the `max_health` field, the collect fix, the
  menu settle/transfer fix, the pillar water fix, the bucket `Item.use` fallback, the `not_placed`
  error detail and the `reachClear`/`inside_player` fix reach it only after the mod is rebuilt and the
  game restarted. The MCP process that ran the session also predates the rebuilt `mcp/dist`; restart
  it to get the alert ordering/fallback changes. The code changes were left uncommitted.

## Resolution (2026-12-16)

Tests: `TerrainGameTests` (16 in-world tests; 32 in total pass), `mcp` unit tests (38 pass), and
`mcp/scripts/e2e-actions.mjs` against a real client: 47 checks with Mekanism and Mekanism Generators installed.

| Section | Result |
| --- | --- |
| 1 | `action.mine` on the floor of a shaft fails at once with `would_fall` (how far, into what). On a bridge it still steps aside. New `action.dig_down` digs a shaft as one task and stops before caves, fluids, bedrock and blocks that need a better tool. |
| 2 | A buried target fails with `buried`, 0 nodes and the `surface` above it. `mine_many` mines what it can get to, lists the rest under `unreachable`, gives up on a patch rather than on each block of it, and takes `approach`. The out-of-reach text no longer suggests `approach=true`. |
| 3 | With every slot full, `item: "empty"` merges the held stack into others, else clicks with a stack that leaves the click to the block (`hand_note`). Only when nothing but tools is left does it fail, naming the held item. |
| 4 | **Cause not confirmed.** A furnace that opens answers `SUCCESS` or `CONSUME`. In vanilla and NeoForge only `Wolf` returns `SUCCESS_NO_ITEM_USED`, and no class found in the kitchen-sink pack explains it either, so some mod's click handler on that server is the likely source. `PlaceTask` already sneaked at furnaces. It now retries once at another neighbour with a longer sneak, closes a GUI that opened instead, and names the clicked block. A GameTest replays the exact answer with an event handler. |
| 5, 8 | Pickup is judged by the game's own boxes; a drop out of reach is given up after one walk and listed in `items_left` with `why`. `progress()` names the drop. The GameTest hangs on the old code. |
| 6 | `player.state` has `may_fly` and `flying`. New `action.fly_to` (with `land`) flies around obstacles, also down a 1x1 shaft. It never grants flight. |
| 7 | Both scripts use `fileURLToPath`. Not run on Windows. |
| 9, 11 | Damage events carry `max_health`; the alert prints it, and follows the result in the same text block. |
| 10, 12 | `menu.transfer` checks the slot's rules (`slot_refused`, `slot_full`, `slot_occupied`), waits for the latency plus 7 quiet ticks, then reports `moved` or fails with `not_moved`. Here the infuser's client side already refused slots 0 to 2, so the late correction was tested with a simulated lagging server, not over a network. |
| 13 | Centring swims against the current with thrust in proportion to the distance; full thrust, as proposed, overshot and failed. In water deeper than 0.4 blocks the game swims instead of jumping, so no pillar can be started there: it now says so and what to do instead. |
| 14 | The move model was right. A goal whose own side is sealed is recognised after 3,000 nodes (`closed_off`) instead of 40,000. |
| 15 | Buckets fall through to `Item.use`, as in the game. The line of sight is checked first, so a full bucket is never poured on the wrong block (`not_in_sight`). |
| 16 | Not an Allay bug. Tasks of a dead player now fail with `dead`, and the death alert says to respawn soon. |
| 17 | `not_placed` names the result, the item, the clicked block and face, and hints at multi-block machines. |
| 18 | Steps two blocks aside, judged by the real bounding box, and tries twice. |
| 19 | Nothing to change. |

Found while testing, and fixed:

* `MineTask`, `PlaceTask` and `UseBlockTask` started work as soon as the block came into reach, with the walk keys still
  pressed. A player who had stepped off the block to break walked back onto it and fell with it.
* `action.use_block` clicked blocks the client saw as air and answered ok. With Mekanism, clicking a machine before the client
  had received it disconnected the client. It now waits briefly for the block and then fails with `no_block`.

Not tested: the full modpack (the test machine lacks the memory; only the water, bucket, alert and flight checks ran in it
before it was stopped), a dedicated server with real network latency, and Windows.

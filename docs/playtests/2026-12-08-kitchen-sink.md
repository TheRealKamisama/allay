# Play-test: a kitchen-sink 1.21.1 pack (AE2, Mekanism, Immersive Engineering)

Second genre after FTB OceanBlock 2: a large "kitchen sink" pack (281 mods: AE2 with ExtendedAE and other add-ons,
Mekanism, Immersive Engineering and Immersive Petroleum, Industrial Foregoing, Ender IO, Draconic Evolution, Botania,
Ars Nouveau, FTB Quests/Essentials/Chunks, KubeJS ...). The goal was AE2 compatibility and progress in the tech mods,
with cheats allowed to save time (items given with `/give`, a creative power source) and quests force-completed where
the pack itself is broken.

## Setup

* The pack is an HMCL bundle; its `.minecraft` folder (mods, config, kubejs, defaultconfigs) was used as the instance
  for `./gradlew runPackClient -PpackDir=<instance> -PpackMemory=7G` under `xvfb-run`. NeoForge 21.1.268, the same as
  the dev environment.
* Yes Steve Model refuses to run outside its launcher ("Unsatisfied runtime environment") and later crashed the client
  from a Jade tooltip, so it was moved out of `mods/`. The language was switched from zh_cn to en_us.
* World "Allay Tech": Peaceful, commands on, `keepInventory` on, `/sethome base` (FTB Essentials) at the build pad.
* Start-up takes 3.5 minutes and the client needs most of the machine's 15 GB; the integrated server lagged up to
  40 s behind in the first minutes.
* Helper scripts (outside the repo): `start.sh` (PACK/MEM variables, keeps the game muted), `stop.sh` (now runs
  "Save and Quit to Title" first and waits until display :101 is free), `kitchen-up.sh` (start, load the world, wait for it).
* Screenshots: `~/claude/allay-packtest/screenshots/kitchen/` (01 create world ... 07 coke oven).

## Applied Energistics 2

Built with given parts: controller, creative energy cell, two drives with 4k cells, fluix cable, a crafting terminal,
a pattern encoding terminal, a pattern provider next to a molecular assembler, and one 1k crafting storage as CPU.

What an agent could and could not do before this session's changes:

1. **A terminal's contents were invisible.** An ME terminal is not a container: the server streams the network's
   contents into a client-side list (the "repo") and the screen asks for items with its own packets. `menu_get` saw
   only the crafting grid, plus "display slots" that showed one of each item with a count of 1. Fixed with
   `integration/ae2` (reflection only, registered when AE2 is loaded):
   * `ae2_terminal`: id, amount and `craftable` of each key, filters, names on request, fluids with their unit.
   * `ae2_extract`: exact counts. Whole stacks with SHIFT_CLICK, the rest one by one onto the cursor (PICKUP_SINGLE),
     then put down in the inventory.
   * `ae2_craft`: AUTO_CRAFT on the entry, then `ConfirmAutoCraftPacket(count, false, autoStart=true)`. Reports
     `started`, or `missing_ingredients` with the plan's missing list (`{"minecraft:iron_ingot":768}`), or the
     submit error code, and returns to the terminal. Verified: 4 and 2 iron blocks autocrafted from a pattern.
2. **`menu_store` called successful stores failures.** AE2 moves shift-clicked items only on the server, so right after
   the click the client still shows them. `menu_store`, `menu_take_all` and shift-click `menu_transfer` now wait until
   the inventory settles (`MenuSettleTask`). Covered by a new GameTest (chest store and take back).
3. **Display and ghost slots.** `menu_get` marks slots by class name: `display` (terminal views, no count), `ghost`
   (filter and pattern slots that hold a copy), `output`; slots of a hidden mode/tab are left out.
4. **Ghost slots ignore container clicks.** AE2's pattern grid is set through its screen, so `screen_click` takes
   `slot` and clicks the middle of a menu slot through the screen. Encoding a pattern then worked with generic tools:
   blank patterns by `menu_store`, iron picked up with `menu_click`, nine `screen_click slot=50..58`, Encode button by
   widget index, the pattern out with `menu_transfer`, into the provider with `menu_store`.
5. **A held tool answers the click.** Opening the terminal kept opening the Network Tool's status screen: the tool in
   hand takes the right-click. `action_use_block` now reports what was `held`, and `item: "empty"` clicks bare-handed.
6. **Hotbar selection out of sync.** After the world loaded, the client showed slot 0 while the server still used slot
   8 (the network tool). The client actor now sends its selection before using the hand when it changed or the player
   object is new.
7. **Which face is the terminal?** A crafting terminal, a pattern encoding terminal and cable share one cable bus
   block; `action_use_block` on the wrong face answers `pass`, and it took five tries to find the terminal on the south
   face. `world_inspect` now lists `ae2_parts` by face. Later in the session the ME network took 295 surplus items
   from a full inventory (`menu_store` through the terminal) and gave back exact counts (`ae2_extract`: 4 gold, 32
   planks) for the IE quests.
8. **Drive orientation** (agent lesson): ME drives do not connect through their front. Both drives were placed facing
   the player, with the front against the controller, and stayed offline ("Device Offline" in Jade, a one-node network
   in the Network Tool). Re-placed with `action_place state={"facing":"north"}`.

Screenshots: 04 (empty terminal), 05-ae2-terminal-items.

## Mekanism

* Osmium, Heat Generator, Metallurgic Infuser, Osmium Tools, Mekanism Steel quests done. Machines were crafted with
  `menu_craft` (Mekanism's shaped recipes work), placed with orientation, and fed with `menu_store`.
* `world_inspect` showed the Heat Generator's energy face (`sides: ["any","north"]`): it outputs only from the front,
  so it was re-placed facing the infuser.
* Coal-fired heat is slow; a `envirocore:creative_energy_source` (a Mekanism creative cube from `/give` is empty)
  and 8 speed upgrades (installed with a sneak-click, `action_use_block sneak=true item=upgrade_speed`) brought the
  infuser to about 1.2 items/s. Enriched iron → steel dust → smelted.
* **Pack bug:** steel dust is unified to `immersiveengineering:dust_steel` and smelts to IE steel, while the quest
  "Mekanism Steel" asks for `mekanism:ingot_steel`, which no recipe produces. Force-completed with
  `/ftbquests change_progress @s complete <id>`.
* **Basic Control Circuit had no recipe for `craft_plan`.** Mekanism machine recipes keep their inputs in their own
  fields (`{"item_input": {"tag": "c:ingots/osmium", "count": 1}, "chemical_input": {...}}`), so `recipes_for` listed
  no ingredients. Machine recipes are now read into ingredients with counts; chemicals and fluids go to
  `other_inputs`, and plan steps carry them as `also_needs`. The plan for an Enrichment Chamber became complete:
  two circuits in the infuser (`also_needs` 20 mB of redstone each), a steel casing, the chamber.
* Infused Alloy: this pack's recipe is copper + redstone, not iron; `recipes_for` showed it at once now that machine
  inputs are read. Energy Cube, Configurator also done (Universal Cables used 10 steel the Steel quest needed: agent
  lesson, check what else needs an item before spending it).
* Steel Casing ×4, Basic Control Circuit ×8 (from the infuser with redstone and osmium), Enrichment Chamber done.
* Mekanism menus sync their gauges through their own channel, so `menu_get` has no progress values;
  `world_inspect` reads energy, and the slot contents show progress.

## Immersive Engineering

* Engineer's Hammer crafted; Coke Oven built from 27 coke bricks with `build_blueprint` (3 layers of `###`) and formed
  by `action_use_block item=hammer` on the middle of a side. New built-in adapter `immersiveengineering_coke_oven`
  (slots input/output/container in/out; data 0 = process_total, 1 = process_left).
* Coal Coke and Creosote: 24 coke taken out with `menu_take_all`; a bucket put in the container slot (2) with two
  `menu_click`s came back as a creosote bucket in slot 3.
* Treated Wood: 32 crafted from planks and four creosote buckets, refilling the one bucket at the oven between crafts.
* Alloy Kiln: red sandstone and furnace bricks into 8 kiln bricks, a 2×2×2 built with `build_blueprint`. Forming it
  took a search: the hammer answered `pass` on every block but the upper right one of the north face (the coke oven
  forms from the middle of a side). New adapter `immersiveengineering_alloy_kiln` (inputs 0/1, fuel 2, output 3; data
  burn_total, burn_left, process_total, process_left) with that hint. Constantan and electrum (4 each) made by placing
  one of each ingot per craft with `menu_click`.
* Blast Furnace: 27 blast bricks (the recipe's `c:bricks/nether` is the nether brick *item*, not the block), built
  and formed from the middle of a side on the first try. New adapter `immersiveengineering_blast_furnace` (input, fuel,
  output, slag; same data layout as the kiln). It made steel and slag, but the integrated server ran far below 20 TPS
  (5 steel in 13 minutes), so 10 steel were given for the Steel quest.
* Industrial Hemp: dirt placed on the pad, hoed, seeded, bonemealed (`action_use_block item=...`), the tops mined.
  Hemp throws its drops 2-3 blocks; the mine task ran out of time collecting them and blamed walls. It now has twice
  the time and says when it ran out of time, and `action_collect_items` reports what it `collected`.
* Steel Plates: the plan correctly needed one hammer for 8 plates, but `menu_craft times=8` made one plate and the
  hammer was lost. It came back into the grid, the next fill looked only at the inventory, and with the inventory full
  the cleanup could not move it, so closing the table threw it off the pad into the sea. Fixed: leftovers go back to
  the inventory before the next fill, the task says why it stops short (`note`) and lists `left_in_grid`, and
  `menu_close` lists grid items it `dropped`. GameTest: sugar from three honey bottles (the bottle comes back).
* Mechanical Components, Water Wheel and Engineer's Workbench: 32 iron and 16 steel plates by hammer, components,
  then the dynamo and the workbench by running `craft_plan`'s steps in order with `menu_craft recipe=<id>` (stick ->
  wire cutter -> copper wire -> wire coils -> LV coil -> dynamo). Problems found on the way, all fixed:
  * The recipe book skips damaged items, so once the hammer had crafted, `menu_craft` judged the hammer recipes
    unaffordable, picked foodcraft's 8-iron recipe for IE plates, and stopped multi-craft runs. Affordability and
    filling now count damaged tools.
  * That 8-iron pattern is also Quark's iron plate block, which wins in the grid: `no_result` became
    `recipe_conflict` naming what the grid makes, and `menu_craft item=` prefers the item's own mod's recipe.
  * On this lagging server the client predicts crafts far ahead of the server (28 plates in 4 s), and the server's
    slot updates undo predicted moves for seconds. Waits for grid leftovers now last up to 5 s, and reports no longer
    blame a full inventory unless the item really does not fit.
  * `craft_plan` "gathered" an LV coil and IE's crafting table (a rule meant for 1:1 conversions), took planks from
    Vinery's apple logs, and deep in the dynamo tree made sticks from witch hazel branches (a BWG recipe filed under
    `minecraft:`) instead of the planks at hand. Fixed with three ranking rules, each with a test.
* `craft_plan` for the Alloy Kiln's inputs showed more planner faults, all fixed:
  * Nickel ingots have 21 recipes in this pack and the planner fetched 12: the furnace recipes came last, so it
    proposed transmuting zinc into nickel in a QMD particle accelerator. It now fetches up to 50, and `recipes.for`
    lists vanilla recipe types first.
  * Three NuclearCraft nickel *blocks* were "gathered" for nickel; gathering a `c:storage_blocks` block now costs what
    it holds (9 ingots). Clay balls, which only a Botania machine makes here, count as gathered (vanilla items with
    only modded recipes are drops).
  * Electrum dust crafted three new Engineer's Hammers (string from `unbound:sloth_fleece`), although the hammer
    comes back from the grid. `recipes_for` now marks such ingredients `kept` (crafting remainder is the same item),
    and the planner needs one and returns it to the pool.
  * Clay came from dirt in a NuclearCraft fluid infuser plus a Botania mana infusion. Clay counted as the "storage
    block" of clay balls (4 balls craft it), which is never gathered; a storage block now needs crafting recipes in
    both directions (cast iron block ↔ ingots), so clay is dug up.

* Wire It Up, Windmill, Mining Drill, Light Engineering and Heavy Engineering: each by running `craft_plan`'s steps
  with `menu_craft recipe=<id>` (script `runplan.sh`), with furnace steps done by hand (terracotta, lead). Basic
  materials (leather, redstone, paper, dye, steel for 16 heavy engineering blocks) were given by command.
  * `craft_plan use_me_network` (new) counts the open ME terminal's contents and lists what to `ae2_extract`. Before,
    plans for 16 light engineering blocks asked to gather gun-steel and raw copper blocks while the network held
    hundreds of iron and copper ingots.
  * 56 hammered plates stopped at 44, and 16 components at 12: the client predicted crafts in a burst and the
    server's corrections came later than any fixed wait. `CraftTask` now waits until the menu has been quiet for 2 s,
    and the next run made all 12 remaining plates at once. A run that ends for lack of room now says so.
  * Inside the drill's plan the Heavy Engineering block came out as "gather" although its own plan is complete
    (still open, below).
* **Metal Press and Crusher: new `ie_multiblocks` / `ie_multiblock`.** IE's manual is not a Patchouli book, so the
  knowledge index only had the quest text ("see the manual"). The new methods read IE's own structure templates and
  return a blueprint for `build_blueprint` plus the block to hammer. The metal press (7 blocks) and the crusher
  (38 blocks: light engineering, scaffolding, fences, hoppers) both formed on the first hammer hit.
* The plate mold: IE's blueprint recipes list only the wire cutter in `getIngredients` and the 3 steel plates as
  `{"basePredicate": {...}, "count": 3}`. `recipes_for` now reads sized ingredients from the JSON when it names more
  inputs, and names the Engineer's Blueprint category (`other_inputs: [{"blueprint": "molds"}]`). The workbench's
  outputs show as `kind: output` slots in `menu_get`; `menu_take_all items=[mold_plate]` made the mold.
* Hoppers: the plan used Quark's chest-from-any-logs recipe, and with oak logs the grid made Quark's oak chests
  (`recipe_conflict` reported it). That recipe only matches *mixed* woods. `recipes_for` now adds `shadowed_by` when a
  recipe does not match a grid of its own ingredients, or (without Polymorph) another recipe is picked first, and
  `craft_plan` and `menu_craft item=` rank such recipes last. (Not yet seen in game after the last change.)
* **Polymorph.** The pack has Polymorph, which decides among same-pattern recipes by the player's choice. `menu_craft`
  now selects its recipe through Polymorph's own message (what its recipe button sends): foodcraft's 8-iron recipe,
  which used to give Quark's plate block, made 4 IE plates.
* Metal Press run: wire mold from the workbench, a creative capacitor on top for power (a `/give` Mekanism creative cube
  is empty), a hopper into the input end; 2 electrum ingots came out as 4 wires. Vacuum tubes from the workbench with
  the components blueprint. Two Engineer's Blueprints look the same in `player_inventory` (the category is in a
  component), so the right one was picked by slot.
* The circuit board needs duroplast, made by bottling phenolic resin, and no recipe for the resin could be found:
  `recipes_for` only indexed item outputs. Fluids under `fluid`/`id` keys are now indexed, and `recipes_for` /
  `recipes_uses` take a fluid id. (Seen in game since: see "Fixed after the playtest".)

## Other Allay problems found and fixed

* **Crafting could use up everything.** This pack's recipe-book fill put whole stacks in the grid, and `CraftTask`
  took the result with a shift-click, which crafts as long as the grid allows; the report also counted the leftovers
  in the grid as used. Results are now taken with a plain click (exactly one craft) and leftovers go back to the
  inventory before reporting.
* **Mining destroyed a machine.** `action_mine` on the Heat Generator without a pickaxe broke it with no drop. It now
  fails with `needs_tool` (and names the tool, e.g. "a pickaxe (iron or better)") unless `allow_no_drop: true`.
* **`menu_store` counted stacks, not items:** a stack the container refused moved from the main inventory to the
  hotbar and was counted as stored. It now reports `stored` items and `left_in_inventory`.
* **`player_state` warns when the terrain is not loaded:** right after creating the world, the lagging server had not
  sent the spawn chunks and the player fell to y=-1750 on the client.
* **A locked hotbar slot.** Something in this pack refuses swaps of the selected hotbar slot on the server, after the
  client predicted them: `item: "empty"` still clicked with the hammer and turned the infuser. Emptying the hand now
  frees another hotbar slot and selects it, never the selected one first.
* **`menu_craft` lost a finished craft:** the second fill produced nothing within 6 ticks and the task failed with
  `no_result` after one alloy brick had been made. It now waits 30 ticks and, after any craft, reports what it made
  with a `note`.
* **`menu_craft times=4` stopped after 2.** The recipe-book fill put several crafts' worth in the grid, so the
  inventory alone looked short. While the grid still shows the recipe's result, the task takes it again.

## Fixed after the playtest (checked in the same world)

* **Fluid automation.** `recipes_for` now indexes fluid outputs and inputs in every form the pack uses: `fluid`/`id`
  keys, fluid tags, IE's compound ingredients (acetaldehyde takes any of three ethanols), the coke oven's numeric
  `"creosote": 500`, NuclearCraft's `{"ingredient": {"fluid"}, "amount": 144}`, and recipes whose codec cannot encode
  on the client (IE's fermenter), rebuilt from their fields. Catalysts (the refinery's silver plate) are `kept`.
  `craft_plan` plans fluids in mB through the machines that make them, counts fluid held in buckets and tanks, and
  adds a `fill` step for a filled container nobody crafts (`item_info` names a bucket's fluid and empty container):
  the circuit board plan is now raw silver → plate, sugar cane → ethanol → acetaldehyde, logs → creosote, resin →
  duroplast (bottling) → circuit board, and the drill's treated wood fills a creosote bucket at the coke oven.
  `action_use_block` with a bucket on a tank reports `fluid_change` (−1000 into a Mekanism tank).
* **Intermediates turned into "gather".** Deep in a tree only one recipe is tried; it was often a storage-block unpack
  or a nugget pack, which loops. Those conversions now rank below smelting, raw ore drops whose only recipes pack them
  or process ore in a machine are mined, and among equal tag members the recipe's own mod's item wins (IE's silver
  ingot for IE's plate). The drill plan has no gathered intermediates left. A block its own mod crafts (steel
  casings) is never "gathered".
* **Look-alike items.** Items with short custom data show `variant` (the blueprint's `molds` / `components`).
* **Grid leftovers.** `menu_craft` counts the crafting grid with the inventory, so leftovers are not "used".
* **Machine values.** `menu_get` adds `machine`: energy, fluid and chemical tanks and progress (Mekanism's infuser:
  7999/8000 FE, 20 mB redstone, progress; the coke oven: 8000/12000 mB creosote).

## Still open

* `craft_plan` still counts some decorative blocks as gatherable (Quark's raw copper bricks for raw copper).
* Fixed: `craft_plan` picked odd tag members and chains (`vinery:apple_log` for planks; copper ingots from a smelted raw copper
  block) and called an ore `no_recipe`; it now prefers `minecraft:` tag members and gathers ores and `raw_*` drops.
* The playtest stopped here (Electronics needs the circuit board; Revolver, Core Sample, Seismic Survey, Projector and
  Mekanism's Universal Cables are untouched). The fluid chain is planned but has not been run machine by machine.
* The very first `screen_click` on "Create New World" timed out after 30 s instead of answering `busy`.
* `stop.sh` used to kill the game without saving: the inventory rolled back to the last autosave. Even with
  `save-all flush` first, 20 steel ingots taken just before a restart were gone afterwards (cause not found); it now
  quits through "Save and Quit to Title" and waits for the title screen, and nothing has been lost since.

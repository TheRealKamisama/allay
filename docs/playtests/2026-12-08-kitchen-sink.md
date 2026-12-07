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
  `save-all flush` first and waits until display :101 is free), `kitchen-up.sh` (start, load the world, wait for it).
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
7. **Drive orientation** (agent lesson): ME drives do not connect through their front. Both drives were placed facing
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
* Mekanism menus sync their gauges through their own channel, so `menu_get` has no progress values;
  `world_inspect` reads energy, and the slot contents show progress.

## Immersive Engineering

* Engineer's Hammer crafted; Coke Oven built from 27 coke bricks with `build_blueprint` (3 layers of `###`) and formed
  by `action_use_block item=hammer` on the middle of a side. New built-in adapter `immersiveengineering_coke_oven`
  (slots input/output/container in/out; data 0 = process_total, 1 = process_left).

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
* **A locked hotbar slot.** Something in this pack refuses swaps of the selected hotbar slot; emptying the hand now
  checks each swap and moves on to the next hotbar slot.

## Still open

* `craft_plan` picks odd tag members and chains (`vinery:apple_log` for planks; copper ingots from a smelted raw copper
  block) and calls an ore `no_recipe` rather than "gather".
* Mekanism GUI values (energy, progress, chemical tanks) are not in `menu_get`.
* The very first `screen_click` on "Create New World" timed out after 30 s instead of answering `busy`.
* `stop.sh` used to kill the game without saving: the inventory rolled back to the last autosave.

#!/usr/bin/env node
// Client-side regression run for the 2026-12-15 play-test: shafts, buried blocks, drops, full hands, refused clicks,
// water, buckets, alerts and flight, through the real MCP server. Builds its arenas with commands 100 blocks up.
// Needs a running dev client inside a world that allows commands (run scripts/e2e-client.mjs first), and `npm run build`.
//   ALLAY_TOKEN_FILE=../mod/run/config/allaymcp/client-token.txt node scripts/e2e-actions.mjs [only]
import { fileURLToPath } from 'node:url';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';

const client = new Client({ name: 'allay-e2e-actions', version: '0.0.0' });
await client.connect(
  new StdioClientTransport({
    command: process.execPath,
    args: [fileURLToPath(new URL('../dist/index.js', import.meta.url))],
    env: { ...process.env },
    stderr: 'inherit',
  }),
);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const only = process.argv[2];
let failures = 0, checks = 0;

/** Calls a tool. Returns {ok, data, text, ms}: data is the result, or an error's data. */
async function call(name, args = {}) {
  const t0 = Date.now();
  const res = await client.callTool({ name, arguments: args }, undefined, { timeout: 300_000 });
  const text = res.content?.map((c) => c.text ?? '').join('\n') ?? '';
  const body = text.split('\n')[0];
  let data = {};
  try { data = JSON.parse(res.isError ? body.slice(body.indexOf(' {') + 1) : body); } catch { /* plain text */ }
  return { ok: !res.isError, data, text, ms: Date.now() - t0 };
}
function check(what, cond, r) {
  checks++;
  if (!cond) failures++;
  console.log(`${cond ? 'ok  ' : 'FAIL'} ${what}${r ? ` (${r.ms} ms)` : ''}${cond ? '' : `\n     ${r?.text?.slice(0, 900)}`}`);
}
const cmd = (command) => call('chat_command', { command });
const X = 1000, Y = 200, Z = 1000;
const at = (x, y, z) => ({ x: X + x, y: Y + y, z: Z + z });
const abs = (x, y, z) => `${X + x} ${Y + y} ${Z + z}`;
const fill = (a, b, block) => cmd(`fill ${abs(...a)} ${abs(...b)} ${block}`);
/** Teleports, and waits until it happened: a big pack's server can be many seconds behind right after loading. */
const tp = async (x, y, z) => {
  await cmd(`tp @s ${X + x} ${Y + y} ${Z + z}`);
  for (let i = 0; i < 240; i++) {
    const p = (await call('player_state')).data.pos;
    if (p && Math.hypot(p.x - X - x, p.z - Z - z) < 0.5) break;
    await sleep(250);
  }
  await sleep(500);
};

/** A fresh stone floor at y=0 (feet at y=1) under 12 blocks of air, with the player on it holding `items`. */
async function arena(title, items, feet = [8.5, 1, 8.5]) {
  console.log(`-- ${title}`);
  await call('menu_close');
  // Build it while hovering over it: in survival the player would fall while there is no floor yet.
  await cmd('gamemode creative');
  await tp(8.5, 20, 8.5);
  await cmd('effect clear @s');
  await fill([0, -8, 0], [16, 24, 16], 'air');
  await fill([0, 0, 0], [16, 0, 16], 'stone');
  await cmd('kill @e[type=item]');
  await cmd('clear @s');
  await tp(...feet);
  for (const i of items) await cmd(`give @s ${i}`);
  await cmd('gamemode survival');
  await cmd('effect give @s instant_health 1 5');
  await tp(...feet);
  await sleep(600);
}
async function group(name, fn) {
  if (!only || name.includes(only)) await fn();
}

const ready = await call('player_state');
if (!ready.ok) {
  console.error(`no world to test in: ${ready.text.slice(0, 300)}`);
  process.exit(2);
}
await cmd('gamerule doMobSpawning false');
await cmd('gamerule doDaylightCycle false');
await cmd('time set day');
await cmd('gamemode creative');
await cmd('gamerule doImmediateRespawn true');
const start = (await call('screen_get', { text: false })).data;
const respawn = start.widgets?.find((w) => w.label === 'Respawn');
if (respawn) await call('screen_click', { widget: respawn.i });
await cmd(`forceload add ${X - 16} ${Z - 16} ${X + 32} ${Z + 32}`);
await tp(8.5, 20, 8.5);
// The arenas' chunks have to be here before commands can build in them.
for (let i = 0; i < 120; i++) {
  if ((await call('world_block', { pos: at(0, 1, 0) })).ok && (await call('world_block', { pos: at(16, 1, 16) })).ok) break;
  await sleep(1000);
}
await sleep(3000);

await group('shaft', async () => {
  await arena('shaft', ['diamond_pickaxe', 'diamond_shovel', 'cobblestone 16']);
  await fill([6, 1, 6], [10, 9, 10], 'dirt');
  await fill([8, 4, 8], [8, 9, 8], 'air');
  await fill([8, 7, 8], [8, 7, 8], 'dirt');
  await tp(8.5, 8, 8.5);
  let r = await call('action_mine', { pos: at(8, 7, 8) });
  check('floor of a shaft: would_fall', !r.ok && r.data.reason === 'would_fall' && r.data.fall === 4, r);
  r = await call('action_mine', { pos: at(8, 7, 8), approach: false });
  check('approach=false breaks it', r.ok && r.data.broken, r);
  await sleep(800);
  r = await call('action_dig_down', { depth: 2 });
  check('dig_down 2', r.ok && r.data.dug === 2 && r.data.depth_gained === 2 && r.data.inventory_change['minecraft:dirt'] >= 2, r);
  r = await call('action_pillar', { height: 4, item: 'cobblestone' });
  check('pillar back up', r.ok && r.data.built === 4, r);
});

await group('buried', async () => {
  await arena('buried', ['diamond_shovel']);
  await fill([0, 1, 0], [16, 9, 16], 'dirt');
  await fill([7, 2, 7], [9, 3, 9], 'gravel');
  await fill([3, 9, 8], [4, 9, 8], 'gravel');
  await tp(8.5, 10, 8.5);
  let r = await call('action_move_to', { pos: at(8, 3, 8), range: 3 });
  check('buried target fails at once', !r.ok && r.data.reason === 'buried' && r.ms < 1000, r);
  r = await call('action_mine_many', { blocks: ['minecraft:gravel'], count: 24, radius: 8 });
  check('mine_many takes the surface and names the rest', r.ok && r.data.mined === 2 && r.data.unreachable?.blocks === 18, r);
  r = await call('action_mine_many', { blocks: ['minecraft:dirt'], count: 3, approach: false });
  check('mine_many approach=false', r.ok && r.data.mined === 3, r);
});

await group('sealed', async () => {
  // On real terrain, where a search has thousands of cells to wander through.
  await arena('sealed', []);
  await cmd('gamemode creative');
  await cmd(`forceload add ${X + 64} ${Z + 64} ${X + 111} ${Z + 111}`);
  await sleep(4000);
  await cmd(`execute positioned ${X + 80}.5 0 ${Z + 80}.5 positioned over motion_blocking_no_leaves run tp @s ~ ~ ~`);
  await sleep(5000);
  await cmd('gamemode survival');
  await sleep(500);
  const me = (await call('player_state')).data.block_pos;
  const c = { x: me.x + 14, y: me.y, z: me.z };
  await cmd(`fill ${c.x - 2} ${c.y - 1} ${c.z - 2} ${c.x + 2} ${c.y + 3} ${c.z + 2} stone`);
  await cmd(`fill ${c.x - 1} ${c.y} ${c.z - 1} ${c.x + 1} ${c.y + 2} ${c.z + 1} air`);
  await sleep(500);
  const r = await call('action_move_to', { pos: c, range: 0 });
  check('sealed room: recognised early', !r.ok && r.data.closed_off === true && r.data.nodes_searched <= 3000, r);
  console.log(`     ${r.text.slice(0, 300)}`);
  await cmd(`fill ${c.x - 2} ${c.y - 1} ${c.z - 2} ${c.x + 2} ${c.y + 3} ${c.z + 2} air`);
});

await group('drops', async () => {
  await arena('drops', [], [8.53, 1, 8.68]);
  await cmd(`summon item ${X + 8.13} ${Y + 1} ${Z + 7.13} {Item:{id:"minecraft:cobblestone",count:2},Motion:[0.0,0.0,0.0]}`);
  await fill([12, 1, 12], [12, 4, 12], 'stone');
  await cmd(`summon item ${X + 12.5} ${Y + 5} ${Z + 12.5} {Item:{id:"minecraft:diamond",count:1},Motion:[0.0,0.0,0.0]}`);
  await sleep(1000);
  const r = await call('action_collect_items', { radius: 6 });
  check('drop at the far edge of the next block', r.ok && r.data.collected?.['minecraft:cobblestone'] === 2, r);
  check('unreachable drop is named, quickly', r.data.items_left?.[0]?.why === 'out_of_reach' && r.ms < 8000, r);
});

await group('hand', async () => {
  await arena('full hand', ['cobblestone 2304']);
  await fill([10, 1, 8], [10, 1, 8], 'chest');
  let r = await call('action_use_block', { pos: at(10, 1, 8), item: 'empty' });
  check('chest opens with every slot full', r.ok && r.data.menu?.open && r.data.hand_note, r);
  r = await call('menu_store', { items: ['cobblestone'] });
  check('store', r.ok && r.data.stored === 27 * 64 && r.data.left_in_inventory === 9 * 64, r);
});

await group('place', async () => {
  await arena('place', ['furnace 4', 'sugar_cane']);
  let r = await call('action_place', { pos: at(10, 1, 8), item: 'minecraft:furnace' });
  check('furnace', r.ok && r.data.placed, r);
  r = await call('action_place', { pos: at(10, 1, 9), item: 'minecraft:furnace', against: 'north' });
  check('furnace against a furnace', r.ok && r.data.placed, r);
  r = await call('action_place', { pos: at(6, 1, 8), item: 'minecraft:sugar_cane' });
  check('a refused spot says who refused', !r.ok && r.data.result === 'fail' && r.data.clicked === 'minecraft:stone', r);
  await fill([5, 1, 5], [5, 1, 5], 'smooth_stone_slab');
  await tp(5.89, 1.5, 5.5);
  r = await call('action_place', { pos: at(6, 1, 5), item: 'minecraft:furnace' });
  check('steps clear of the target', r.ok && r.data.placed, r);
});

await group('transfer', async () => {
  await arena('transfer', ['cobblestone 20', 'coal 10']);
  await fill([10, 1, 8], [10, 1, 8], 'furnace');
  await call('action_use_block', { pos: at(10, 1, 8) });
  let r = await call('menu_transfer', { from: 30, to: 1 });
  check('slot_refused', !r.ok && r.data.reason === 'slot_refused', r);
  r = await call('menu_transfer', { from: 31, to: 1, count: 3 });
  check('moved 3', r.ok && r.data.moved === 3, r);
  r = await call('menu_get', { detail: true });
  check('3 fuel in the slot, 7 left', JSON.stringify(r.data.slots).includes('"count":7'), r);
});

await group('water', async () => {
  await arena('water', ['cobblestone 8']);
  await fill([2, 1, 7], [14, 2, 9], 'stone');
  await fill([3, 1, 8], [14, 2, 8], 'air');
  await fill([3, 1, 8], [3, 1, 8], 'water');
  await sleep(4000);
  await tp(5.9, 1, 8.5);
  let r = await call('action_pillar', { height: 2, item: 'cobblestone' });
  check('deep current: says it is too deep', !r.ok && r.data.in_water === true, r);
  await tp(9.9, 1, 8.5);
  r = await call('action_pillar', { height: 2, item: 'cobblestone' });
  check('shallow current: pillars up', r.ok && r.data.built === 2, r);
});

await group('bucket', async () => {
  await arena('bucket', ['bucket']);
  await fill([4, 1, 7], [6, 1, 9], 'stone');
  await fill([5, 1, 8], [5, 1, 8], 'lava');
  await fill([11, 1, 8], [11, 3, 8], 'stone');
  let r = await call('action_use_block', { pos: at(5, 1, 8), item: 'minecraft:bucket' });
  check('scoops a source', r.ok && r.data.fluid_change?.['minecraft:lava'] === 1000, r);
  r = await call('action_use_block', { pos: at(11, 1, 8), item: 'minecraft:lava_bucket', face: 'east', approach: false });
  check('does not pour through a wall', !r.ok && r.data.reason === 'not_in_sight', r);
  r = await call('action_use_block', { pos: at(11, 1, 8), item: 'minecraft:lava_bucket', face: 'west' });
  check('pours against a face', r.ok && r.data.fluid_change?.['minecraft:lava'] === -1000, r);
  const b = await call('world_block', { pos: at(10, 1, 8) });
  check('lava is where it was asked for', b.text.includes('minecraft:lava'), b);
});

await group('alert', async () => {
  await arena('alert', []);
  await cmd('attribute @s minecraft:generic.max_health base set 23.5');
  await cmd('effect give @s instant_health 1 5');
  await sleep(1000);
  await call('player_state');
  await cmd('damage @s 1.5 minecraft:generic');
  await sleep(700);
  const r = await call('player_state');
  check('result first, then the alert with the real maximum', r.text.startsWith('{') && /\nALERT .*health now 2\d(\.\d)?\/23\.5/.test(r.text), r);
  await cmd('attribute @s minecraft:generic.max_health base set 20');
});

await group('flight', async () => {
  await arena('flight', [], [3.5, 1, 8.5]);
  await fill([8, 1, 0], [8, 8, 16], 'stone');
  let r = await call('action_fly_to', { pos: at(13, 3, 8) });
  check('survival: cannot_fly', !r.ok && r.data.reason === 'cannot_fly', r);
  await cmd('gamemode creative');
  await sleep(500);
  r = await call('action_fly_to', { pos: at(13, 3, 8), range: 0 });
  check('over the wall, hovering', r.ok && r.data.flying && Math.abs(r.data.pos.y - Y - 3) < 0.8, r);
  await sleep(2000);
  let s = await call('player_state');
  check('still hovering 2 s later', s.data.flying === true && Math.abs(s.data.pos.y - r.data.pos.y) < 0.3 && Math.abs(s.data.pos.x - r.data.pos.x) < 0.3, s);
  r = await call('action_fly_to', { pos: at(3, 1, 8), land: true });
  check('back and landed', r.ok && r.data.flying === false, r);
  // Flight from an item or server: the attribute, in survival.
  await cmd('gamemode survival');
  await cmd('attribute @s neoforge:creative_flight base set 1');
  await sleep(500);
  s = await call('player_state');
  check('may_fly by attribute', s.data.may_fly === true && s.data.game_mode === 'survival', s);
  // A 1x1 shaft, the case the report could not descend.
  await fill([2, 1, 2], [4, 9, 4], 'stone');
  await fill([3, 1, 3], [3, 9, 3], 'air');
  r = await call('action_fly_to', { pos: at(3, 1, 3), range: 0, land: true });
  check('down a 1x1 shaft', r.ok && Math.abs(r.data.pos.y - Y - 1) < 0.1, r);
  r = await call('action_fly_to', { pos: at(13, 1, 13), range: 1, land: true });
  check('and out again', r.ok && !r.data.flying, r);
  await cmd('attribute @s neoforge:creative_flight base set 0');
});

// Only with Mekanism installed: machines whose server side knows slot rules the client side does not.
if ((await call('item_info', { item: 'mekanism:metallurgic_infuser' })).ok) {
  await group('mekanism', async () => {
    await arena('mekanism infuser', ['mekanism:ingot_osmium 28']);
    await fill([10, 1, 8], [10, 1, 8], 'mekanism:metallurgic_infuser');
    let r = await call('action_use_block', { pos: at(10, 1, 8) });
    check('infuser opens', r.ok && r.data.menu?.open, r);
    const player = r.data.menu.sections.find((s) => s.owner === 'player');
    const m = (await call('menu_get', { detail: true })).data;
    const from = m.slots.find((s) => s.id === 'mekanism:ingot_osmium').slot;
    const left = async () => (await call('menu_get', { detail: true })).data.slots.filter((s) => s.id === 'mekanism:ingot_osmium' && s.slot >= player.first_slot).reduce((n, s) => n + s.count, 0);
    let had = await left(), accepted = 0;
    for (let to = 0; to < player.first_slot; to++) {
      r = await call('menu_transfer', { from, to, count: 3 });
      await sleep(500);
      const now = await left();
      console.log(`     slot ${to}: ${r.ok ? `moved ${r.data.moved}` : r.data.reason}; inventory ${had} -> ${now}`);
      check(`slot ${to}: the answer matches what happened`, r.ok ? had - now === r.data.moved && r.data.moved > 0 : now === had, r);
      if (r.ok) accepted++;
      had = now;
    }
    check('some slot takes osmium', accepted > 0);

    await arena('mekanism heat generator', ['charcoal 20', 'coal 17']);
    if ((await call('item_info', { item: 'mekanismgenerators:heat_generator' })).ok) {
      await fill([10, 1, 8], [10, 1, 8], 'mekanismgenerators:heat_generator');
      await call('action_use_block', { pos: at(10, 1, 8) });
      const coal = (await call('menu_get', { detail: true })).data.slots.find((s) => s.id === 'minecraft:coal').slot;
      for (const to of [0, 1]) {
        r = await call('menu_transfer', { from: coal, to, count: 5 });
        console.log(`     slot ${to}: ${r.text.slice(0, 160)}`);
        check(`heat generator slot ${to}: moved or said why not`, r.ok ? r.data.moved > 0 : ['slot_refused', 'not_moved'].includes(r.data.reason), r);
      }
      r = await call('menu_transfer', { from: coal });
      check('shift-click finds the fuel slot', r.ok && r.data.moved > 0, r);
    }

    await arena('mekanism digital miner', ['mekanism:digital_miner', 'mekanism:basic_universal_cable 4', 'stone 4']);
    await fill([10, 1, 7], [10, 1, 7], 'stone');
    r = await call('action_place', { pos: at(10, 1, 8), item: 'mekanism:digital_miner', against: 'down' });
    check('digital miner without room: says the block refused', !r.ok && r.data.result === 'fail' && r.text.includes('multi-block'), r);
    r = await call('action_place', { pos: at(8, 1, 12), item: 'mekanism:digital_miner', against: 'down' });
    check('digital miner with room', r.ok && r.data.placed, r);
    await fill([4, 1, 4], [4, 1, 4], 'mekanism:basic_universal_cable');
    await tp(4.89, 1.7, 4.5);
    r = await call('action_place', { pos: at(5, 1, 4), item: 'minecraft:stone' });
    check('steps off a cable that overlaps the target', r.ok && r.data.placed, r);
  });
}

await call('menu_close');
if (!checks) failures++;
console.log(failures ? `\n${failures} FAILURE(S) in ${checks} checks` : `\nE2E ACTIONS OK (${checks} checks)`);
await client.close();
process.exit(failures ? 1 : 0);

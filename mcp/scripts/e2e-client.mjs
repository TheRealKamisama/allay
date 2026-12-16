#!/usr/bin/env node
// End-to-end smoke test through the real MCP server (stdio), the way an agent uses Allay.
// Needs a running dev client (`xvfb-run -a ./gradlew runClient`) and `npm run build`.
//   ALLAY_TOKEN_FILE=../mod/run/config/allaymcp/client-token.txt node scripts/e2e-client.mjs
import { fileURLToPath } from 'node:url';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';

const transport = new StdioClientTransport({
  command: process.execPath,
  args: [fileURLToPath(new URL('../dist/index.js', import.meta.url))],
  env: { ...process.env },
  stderr: 'inherit',
});
const client = new Client({ name: 'allay-e2e', version: '0.0.0' });
await client.connect(transport);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let failures = 0;
async function call(name, args = {}, { quiet = false, expectError = false } = {}) {
  const res = await client.callTool({ name, arguments: args });
  const text = res.content?.map((c) => c.text).join('\n') ?? '';
  const bad = !!res.isError !== expectError;
  if (bad) failures++;
  if (!quiet || bad) console.log(`${bad ? 'FAIL' : 'ok  '} ${name} ${JSON.stringify(args).slice(0, 80)}\n     ${text.slice(0, 600).replace(/\n/g, ' ')}`);
  try { return JSON.parse(text); } catch { return text; }
}
async function tools() {
  return (await client.listTools()).tools.map((t) => t.name);
}

await call('allay_status');
let names = await tools();
console.log(`tools at start: ${names.length}`);

// From the title screen into a fresh world, using only screen tools.
for (let i = 0; i < 6; i++) {
  const s = await call('screen_get', { text: false }, { quiet: true });
  if (!s.open) break;
  const labels = s.widgets?.map((w) => w.label) ?? [];
  const pick = ['Continue', 'Singleplayer', 'Create New World'].find((l) => labels.includes(l));
  if (!pick) { console.log('screen without a known button:', s.title, labels); break; }
  if (pick === 'Create New World' && s.class.endsWith('SelectWorldScreen')) {
    await call('screen_click', { widget: s.widgets.find((w) => w.label === pick).i });
    continue;
  }
  if (pick === 'Create New World') {
    const cmd = s.widgets.find((w) => w.label?.startsWith('Allow Commands: OFF'));
    if (cmd) await call('screen_click', { widget: cmd.i });
  }
  await call('screen_click', { widget: s.widgets.find((w) => w.label === pick).i });
  await sleep(1500);
}
for (let i = 0; i < 90; i++) {
  const st = await call('allay_status', {}, { quiet: true });
  if (JSON.stringify(st).includes('"singleplayer"')) break;
  await sleep(2000);
}
await sleep(3000);
names = await tools();
console.log(`tools in world: ${names.length}`);
for (const t of ['player_state', 'world_inspect', 'knowledge_search', 'build_blueprint', 'screen_get', 'craft_plan', 'bot_spawn']) {
  if (!names.includes(t)) { console.log(`FAIL missing tool ${t}`); failures++; }
}

const me = await call('player_state');
await call('world_summary', { radius: 8 });
await call('item_info', { item: 'minecraft:diamond_pickaxe' });
await call('knowledge_sources');
await call('knowledge_search', { query: 'neoforge' });
await call('chat_command', { command: 'give @s minecraft:oak_log 6' });
await call('chat_command', { command: 'give @s minecraft:furnace 1' });
await call('craft_plan', { item: 'minecraft:crafting_table' });
await call('menu_craft', { item: 'minecraft:oak_planks', times: 2 });
const p = me.block_pos;
// A spot beside us with ground under it: worlds are random, and the spawn can be on a slope.
let spot = { x: p.x + 2, y: p.y, z: p.z };
for (const [dx, dz] of [[2, 0], [-2, 0], [0, 2], [0, -2], [1, 0], [-1, 0], [0, 1], [0, -1]]) {
  const below = await call('world_block', { pos: { x: p.x + dx, y: p.y - 1, z: p.z + dz } }, { quiet: true });
  if (below.solid) { spot = { x: p.x + dx, y: p.y, z: p.z + dz }; break; }
}
const before = await call('world_inspect', { pos: spot }, { quiet: true });
if (before.block?.id !== 'minecraft:air') await call('action_mine', { pos: spot });
await call('action_place', { pos: spot, item: 'minecraft:furnace' });
await call('world_inspect', { pos: spot });
await call('action_use_block', { pos: spot });
await call('menu_get');
await call('menu_close');
await call('build_verify', { origin: spot, blueprint: { blocks: [{ x: 0, y: 0, z: 0, block: 'minecraft:furnace' }] } });
await call('hud_get', { limit: 10 });
const ev = await call('allay_events', {});
console.log(`events: ${JSON.stringify(ev).slice(0, 400)}`);
// Unreachable target (deep underground): must fail quickly with a reason, not hang.
const t0 = Date.now();
await call('action_move_to', { pos: { x: p.x, y: -50, z: p.z }, timeout_s: 40 }, { expectError: true });
console.log(`unreachable move answered in ${((Date.now() - t0) / 1000).toFixed(1)}s`);

console.log(failures ? `\n${failures} FAILURE(S)` : '\nE2E OK');
await client.close();
process.exit(failures ? 1 : 0);

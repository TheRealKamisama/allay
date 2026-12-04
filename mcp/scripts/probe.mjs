#!/usr/bin/env node
// Dev tool: send raw JSON-RPC calls to an Allay bridge and print the results.
//   node mcp/scripts/probe.mjs <token-file> '[["rpc.hello",{}],["screen.get",{"limit":30}]]' [ws://127.0.0.1:25580/allay]
// Calls run one after another. Useful for smoke-testing a dev client (`./gradlew runClient`, even under xvfb-run).
import fs from 'node:fs';
import WebSocket from 'ws';

const [tokenFile, callsJson, url = 'ws://127.0.0.1:25580/allay'] = process.argv.slice(2);
if (!tokenFile || !callsJson) {
  console.error('usage: probe.mjs <token-file> <json array of [method, params]> [url]');
  process.exit(2);
}
const token = fs.readFileSync(tokenFile, 'utf8').trim();
const calls = JSON.parse(callsJson);
const ws = new WebSocket(url, { headers: { Authorization: `Bearer ${token}` } });
const pending = new Map();
let id = 0;
ws.on('message', (d) => {
  const m = JSON.parse(d.toString());
  if (m.id !== undefined && pending.has(m.id)) {
    pending.get(m.id)(m);
    pending.delete(m.id);
  } else if (m.method) {
    console.log(`-- event ${JSON.stringify(m.params)}`);
  }
});
ws.on('error', (e) => {
  console.error(`connection error: ${e.message}`);
  process.exit(1);
});
ws.on('open', async () => {
  for (const [method, params] of calls) {
    const res = await new Promise((resolve) => {
      const i = ++id;
      pending.set(i, resolve);
      ws.send(JSON.stringify({ jsonrpc: '2.0', id: i, method, params: params ?? {} }));
    });
    console.log(`== ${method} ${JSON.stringify(res.result ?? { error: res.error })}`);
  }
  ws.close();
});

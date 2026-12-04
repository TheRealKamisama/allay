#!/usr/bin/env node
// Keeps one Allay MCP server session open and exposes it on a local HTTP port, so a person (or a test
// harness) can call MCP tools one at a time from a shell, with the event buffer kept between calls.
//   ALLAY_TOKEN_FILE=... node scripts/mcp-shell.mjs [port]          (default port 25590, 127.0.0.1 only)
//   node scripts/mcp-shell.mjs call <tool> ['<json args>'] [port]   (client side)
import http from 'node:http';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';

if (process.argv[2] === 'call') {
  const [, , , tool, args = '{}', port = '25590'] = process.argv;
  const body = JSON.stringify({ name: tool, arguments: JSON.parse(args) });
  const req = http.request({ host: '127.0.0.1', port: Number(port), method: 'POST', path: '/call' }, (res) => {
    let out = '';
    res.on('data', (c) => (out += c));
    res.on('end', () => {
      process.stdout.write(out.endsWith('\n') ? out : out + '\n');
      process.exit(res.statusCode === 200 ? 0 : 1);
    });
  });
  req.on('error', (e) => {
    console.error(`mcp-shell not reachable on ${port}: ${e.message}`);
    process.exit(2);
  });
  req.end(body);
} else {
  const port = Number(process.argv[2] ?? 25590);
  const client = new Client({ name: 'allay-shell', version: '0.0.0' });
  await client.connect(
    new StdioClientTransport({
      command: process.execPath,
      args: [new URL('../dist/index.js', import.meta.url).pathname],
      env: { ...process.env },
      stderr: 'inherit',
    }),
  );
  http
    .createServer((req, res) => {
      let body = '';
      req.on('data', (c) => (body += c));
      req.on('end', async () => {
        try {
          if (req.url === '/tools') {
            const { tools } = await client.listTools();
            res.end(tools.map((t) => t.name).join('\n'));
            return;
          }
          const { name, arguments: args } = JSON.parse(body);
          const r = await client.callTool({ name, arguments: args ?? {} }, undefined, { timeout: 900_000 });
          const text = (r.content ?? []).map((c) => c.text ?? '').join('\n');
          res.statusCode = r.isError ? 500 : 200;
          res.end(text);
        } catch (e) {
          res.statusCode = 500;
          res.end(String(e?.message ?? e));
        }
      });
    })
    .listen(port, '127.0.0.1', () => console.error(`[mcp-shell] listening on 127.0.0.1:${port}`));
}

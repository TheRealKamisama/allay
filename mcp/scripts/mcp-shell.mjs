#!/usr/bin/env node
// Keeps one Allay MCP server session open and exposes it on a local HTTP port, so a person (or a test
// harness) can call MCP tools one at a time from a shell, with the event buffer kept between calls.
//   ALLAY_TOKEN_FILE=... node scripts/mcp-shell.mjs [port]          (default port 25590, 127.0.0.1 only)
//   node scripts/mcp-shell.mjs call <tool> ['<json args>'] [port]   (client side)
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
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
      args: [fileURLToPath(new URL('../dist/index.js', import.meta.url))],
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
          // Images (screen_screenshot) are saved to files: the shell prints their paths.
          const text = (r.content ?? [])
            .map((c) => {
              if (c.type !== 'image') return c.text ?? '';
              const dir = process.env.ALLAY_SHELL_IMAGES ?? path.join(os.tmpdir(), 'allay-shell');
              fs.mkdirSync(dir, { recursive: true });
              const file = path.join(dir, `shot-${Date.now()}.${c.mimeType === 'image/png' ? 'png' : 'jpg'}`);
              fs.writeFileSync(file, Buffer.from(c.data, 'base64'));
              return `[image ${c.mimeType} saved to ${file}]`;
            })
            .join('\n');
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

#!/usr/bin/env node
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { loadConfig } from "./config.js";
import { AllayMcpServer } from "./server.js";

// stdout carries the MCP protocol: all diagnostics go to stderr.
async function main() {
  const config = loadConfig();
  const allay = new AllayMcpServer(config);
  await allay.server.connect(new StdioServerTransport());
  console.error(`[allay-mcp] bridges: ${config.endpoints.map((e) => `${e.name}=${e.url}`).join(", ")}`);
  await allay.start();
  for (const c of allay.connections.values()) {
    console.error(`[allay-mcp] ${c.name}: ${c.state}${c.lastError ? ` (${c.lastError})` : ""}`);
  }
}

main().catch((err) => {
  console.error("[allay-mcp] fatal:", err);
  process.exit(1);
});

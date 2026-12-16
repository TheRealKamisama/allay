import { type BridgeConnection, type MethodInfo, RpcError } from "./bridge.js";

/** JSON Schema object as used in MCP tool definitions. */
export type JsonSchema = Record<string, unknown> & { type?: string; properties?: Record<string, unknown> };

export interface ToolDef {
  name: string;
  description: string;
  inputSchema: JsonSchema & { type: "object" };
}

export type ToolContent = { type: "text"; text: string } | { type: "image"; data: string; mimeType: string };

export interface ToolResult {
  [key: string]: unknown;
  content: ToolContent[];
  isError?: boolean;
}

/** A tool implemented in this process (not proxied to the mod). */
export interface NativeTool {
  def: ToolDef;
  run(args: Record<string, unknown>, ctx: ToolContext): Promise<unknown>;
}

export interface ToolContext {
  connections: Map<string, BridgeConnection>;
  /** Picks the connection named in args.connection, or the default. */
  pick(name?: unknown): BridgeConnection;
}

/** `world.block` → `world_block`. MCP tool names may only use [A-Za-z0-9_-]. */
export function toolName(method: string): string {
  return method.replace(/[^A-Za-z0-9_-]/g, "_");
}

/** Methods that are part of the session plumbing and never exposed as tools. */
const HIDDEN = new Set(["rpc.hello", "rpc.describe", "rpc.cancel"]);

/**
 * Builds the proxied tool list from every open connection. A method appears once; if several
 * connections offer it, the `connection` argument selects which one (default: first listed).
 */
export function buildProxiedTools(conns: BridgeConnection[]): { defs: ToolDef[]; routes: Map<string, string> } {
  const byTool = new Map<string, { info: MethodInfo; offeredBy: string[] }>();
  for (const c of conns) {
    if (c.state !== "open") continue;
    for (const m of c.methods) {
      if (!m.allowed || HIDDEN.has(m.name)) continue;
      const name = toolName(m.name);
      const existing = byTool.get(name);
      if (existing) existing.offeredBy.push(c.name);
      else byTool.set(name, { info: m, offeredBy: [c.name] });
    }
  }

  const multi = conns.length > 1;
  const defs: ToolDef[] = [];
  const routes = new Map<string, string>();
  for (const [name, { info, offeredBy }] of [...byTool.entries()].sort(([a], [b]) => a.localeCompare(b))) {
    const schema = cloneSchema(info.params);
    if (multi) {
      schema.properties = {
        ...(schema.properties ?? {}),
        connection: {
          type: "string",
          enum: offeredBy,
          description: `Which Allay bridge to use (default "${offeredBy[0]}").`,
        },
      };
    }
    if (info.long && !(schema.properties && "timeout_s" in schema.properties)) {
      schema.properties = {
        ...(schema.properties ?? {}),
        timeout_s: { type: "number", description: "Give up after this many seconds." },
      };
    }
    let description = info.description;
    if (info.long) description += " (Long-running: returns when finished; action_stop cancels it.)";
    defs.push({ name, description, inputSchema: schema });
    routes.set(name, info.name);
  }
  return { defs, routes };
}

function cloneSchema(params: Record<string, unknown> | undefined): JsonSchema & { type: "object" } {
  const copy = params ? (structuredClone(params) as JsonSchema) : {};
  return { ...copy, type: "object", properties: (copy.properties as Record<string, unknown>) ?? {} };
}

/**
 * A result whose `image` is `{data, mime}` (screen.screenshot) becomes an MCP image block, so the model sees the
 * picture, followed by the rest of the result as JSON text.
 */
export function ok(value: unknown): ToolResult {
  if (value && typeof value === "object" && !Array.isArray(value)) {
    const { image, ...rest } = value as Record<string, unknown>;
    const img = image as { data?: unknown; mime?: unknown } | undefined;
    if (img && typeof img.data === "string" && typeof img.mime === "string") {
      return { content: [{ type: "image", data: img.data, mimeType: img.mime }, { type: "text", text: JSON.stringify(rest) }] };
    }
  }
  return { content: [{ type: "text", text: typeof value === "string" ? value : JSON.stringify(value) }] };
}

/**
 * Adds an alert below a result's own text, in the same block: a caller that joins or reorders content blocks then still
 * finds the result first.
 */
export function withAlert(result: ToolResult, alert: string): ToolResult {
  const content = [...result.content];
  const last = content.at(-1);
  if (last?.type === "text") content[content.length - 1] = { ...last, text: `${last.text}\n${alert}` };
  else content.push({ type: "text", text: alert });
  return { ...result, content };
}

export function fail(err: unknown): ToolResult {
  if (err instanceof RpcError) {
    const detail = err.data !== undefined ? ` ${JSON.stringify(err.data)}` : "";
    return { content: [{ type: "text", text: `Error ${err.code}: ${err.message}${detail}` }], isError: true };
  }
  return { content: [{ type: "text", text: `Error: ${(err as Error)?.message ?? String(err)}` }], isError: true };
}

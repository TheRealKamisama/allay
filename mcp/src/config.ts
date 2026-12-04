import { existsSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join, resolve } from "node:path";

/** One Allay bridge (a game client or a dedicated server) that the MCP server talks to. */
export interface EndpointConfig {
  name: string;
  url: string;
  token?: string;
  /** Path to a file holding the token; read at connect time so a regenerated token is picked up. */
  tokenFile?: string;
  /** Reconnect automatically when the game restarts. Default true. */
  reconnect?: boolean;
}

export interface AllayConfig {
  endpoints: EndpointConfig[];
  /** Default per-call timeout for non-long methods, in seconds. */
  callTimeoutS: number;
  /** Upper bound for long-running actions, in seconds. */
  longCallTimeoutS: number;
  /** How many events to keep per connection. */
  eventBuffer: number;
}

export const DEFAULT_CLIENT_URL = "ws://127.0.0.1:25580/allay";

const DEFAULTS: Omit<AllayConfig, "endpoints"> = {
  callTimeoutS: 30,
  longCallTimeoutS: 600,
  eventBuffer: 500,
};

/**
 * Configuration sources, first match wins:
 *  1. ALLAY_CONFIG=<path to json>
 *  2. ./allay.config.json
 *  3. ~/.config/allay/config.json
 *  4. Environment only: ALLAY_URL (default client bridge), ALLAY_TOKEN or ALLAY_TOKEN_FILE.
 */
export function loadConfig(env: NodeJS.ProcessEnv = process.env, cwd = process.cwd()): AllayConfig {
  const candidates = [
    env.ALLAY_CONFIG,
    join(cwd, "allay.config.json"),
    join(homedir(), ".config", "allay", "config.json"),
  ].filter((p): p is string => !!p);

  for (const path of candidates) {
    if (existsSync(path)) {
      const raw = JSON.parse(readFileSync(path, "utf8")) as Partial<AllayConfig>;
      return normalize(raw, resolve(path, ".."));
    }
  }

  return normalize(
    {
      endpoints: [
        {
          name: "local",
          url: env.ALLAY_URL ?? DEFAULT_CLIENT_URL,
          token: env.ALLAY_TOKEN,
          tokenFile: env.ALLAY_TOKEN_FILE,
        },
      ],
    },
    cwd,
  );
}

export function normalize(raw: Partial<AllayConfig>, baseDir: string): AllayConfig {
  const endpoints = (raw.endpoints ?? []).map((e, i) => {
    if (!e.url) throw new Error(`endpoint #${i} has no url`);
    return {
      name: e.name ?? (i === 0 ? "local" : `endpoint${i}`),
      url: e.url,
      token: e.token,
      tokenFile: e.tokenFile ? resolve(baseDir, expandHome(e.tokenFile)) : undefined,
      reconnect: e.reconnect ?? true,
    } satisfies EndpointConfig;
  });
  const names = new Set<string>();
  for (const e of endpoints) {
    if (names.has(e.name)) throw new Error(`duplicate endpoint name "${e.name}"`);
    names.add(e.name);
  }
  return { ...DEFAULTS, ...raw, endpoints };
}

export function resolveToken(e: EndpointConfig): string | undefined {
  if (e.token) return e.token;
  if (e.tokenFile && existsSync(e.tokenFile)) return readFileSync(e.tokenFile, "utf8").trim();
  return undefined;
}

function expandHome(p: string): string {
  return p.startsWith("~/") ? join(homedir(), p.slice(2)) : p;
}

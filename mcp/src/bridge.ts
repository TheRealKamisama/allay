import { EventEmitter } from "node:events";
import WebSocket from "ws";
import { type EndpointConfig, resolveToken } from "./config.js";

/** Metadata the mod returns from rpc.describe for each method. */
export interface MethodInfo {
  name: string;
  description: string;
  scope: string;
  params: Record<string, unknown>;
  long: boolean;
  allowed: boolean;
  unavailable?: string;
}

export interface HelloInfo {
  protocol: number;
  mod_version: string;
  minecraft: string;
  side: "client" | "server";
  mode: string;
  scopes: string[];
  player?: unknown;
  features?: Record<string, unknown>;
}

export interface BridgeEvent {
  type: string;
  tick?: number;
  data?: unknown;
  /** Monotonic sequence number assigned locally, used for `since` polling. */
  seq: number;
  receivedAt: string;
}

export class RpcError extends Error {
  constructor(
    readonly code: number,
    message: string,
    readonly data?: unknown,
  ) {
    super(message);
    this.name = "RpcError";
  }
}

export type ConnectionState = "idle" | "connecting" | "open" | "closed";

interface Pending {
  resolve: (v: unknown) => void;
  reject: (e: Error) => void;
  timer: NodeJS.Timeout;
}

/**
 * A single WebSocket JSON-RPC connection to an Allay bridge.
 * Emits "open" (after hello+describe succeed), "close", "event" (BridgeEvent) and "methods" (method list changed).
 */
export class BridgeConnection extends EventEmitter {
  state: ConnectionState = "idle";
  hello?: HelloInfo;
  methods: MethodInfo[] = [];
  lastError?: string;

  private ws?: WebSocket;
  private nextId = 1;
  private pending = new Map<number, Pending>();
  private events: BridgeEvent[] = [];
  private seq = 0;
  private reconnectTimer?: NodeJS.Timeout;
  private reconnectDelayMs = 1000;
  private closedByUser = false;

  constructor(
    readonly endpoint: EndpointConfig,
    private readonly opts: { callTimeoutS: number; longCallTimeoutS: number; eventBuffer: number },
    private readonly wsFactory: (url: string, headers: Record<string, string>) => WebSocket = (url, headers) =>
      new WebSocket(url, { headers, maxPayload: 64 * 1024 * 1024 }),
  ) {
    super();
  }

  get name(): string {
    return this.endpoint.name;
  }

  /** Connects and performs the hello/describe handshake. Resolves once usable; rejects on failure. */
  async connect(): Promise<void> {
    this.closedByUser = false;
    clearTimeout(this.reconnectTimer);
    const token = resolveToken(this.endpoint);
    if (!token) {
      this.lastError = `no token configured for "${this.name}" (set token or tokenFile)`;
      this.state = "closed";
      throw new Error(this.lastError);
    }
    this.state = "connecting";
    const ws = this.wsFactory(this.endpoint.url, { Authorization: `Bearer ${token}` });
    this.ws = ws;
    // Keep a permanent listener so late socket errors never become unhandled 'error' events.
    ws.on("error", (err) => {
      this.lastError = err.message;
    });

    await new Promise<void>((resolve, reject) => {
      const onError = (err: Error) => {
        cleanup();
        reject(err);
      };
      const onUnexpected = (_req: unknown, res: { statusCode?: number }) => {
        cleanup();
        reject(new Error(`bridge refused the connection (HTTP ${res.statusCode ?? "?"}); check the token`));
      };
      const onOpen = () => {
        cleanup();
        resolve();
      };
      const cleanup = () => {
        ws.off("error", onError);
        ws.off("open", onOpen);
        ws.off("unexpected-response", onUnexpected);
      };
      ws.once("error", onError);
      ws.once("open", onOpen);
      ws.once("unexpected-response", onUnexpected);
    }).catch((err: Error) => {
      this.state = "closed";
      this.lastError = err.message;
      this.scheduleReconnect();
      throw err;
    });

    ws.on("message", (data) => this.onMessage(data.toString()));
    ws.on("close", () => this.onClose());

    this.state = "open";
    this.reconnectDelayMs = 1000;
    try {
      this.hello = (await this.call("rpc.hello", {})) as HelloInfo;
      await this.refreshMethods();
    } catch (err) {
      this.lastError = (err as Error).message;
      ws.close();
      throw err;
    }
    this.emit("open");
  }

  async refreshHello(): Promise<void> {
    this.hello = (await this.call("rpc.hello", {}, 5)) as HelloInfo;
  }

  async refreshMethods(): Promise<void> {
    const res = (await this.call("rpc.describe", {})) as { methods: MethodInfo[] };
    this.methods = res.methods;
    this.emit("methods");
  }

  close(): void {
    this.closedByUser = true;
    clearTimeout(this.reconnectTimer);
    const ws = this.ws;
    if (!ws) return;
    if (ws.readyState === WebSocket.CONNECTING) ws.terminate();
    else ws.close();
  }

  /** Calls a bridge method. Long methods get the long timeout unless `timeout_s` is passed. */
  call(method: string, params: Record<string, unknown> = {}, timeoutS?: number): Promise<unknown> {
    const ws = this.ws;
    if (!ws || this.state !== "open" || ws.readyState !== WebSocket.OPEN) {
      return Promise.reject(
        new RpcError(-32003, `connection "${this.name}" is not open${this.lastError ? ` (${this.lastError})` : ""}`),
      );
    }
    const info = this.methods.find((m) => m.name === method);
    const requested = typeof params.timeout_s === "number" ? params.timeout_s + 5 : undefined;
    const limit = timeoutS ?? requested ?? (info?.long ? this.opts.longCallTimeoutS : this.opts.callTimeoutS);
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new RpcError(-32004, `${method} timed out after ${limit}s`));
      }, limit * 1000);
      this.pending.set(id, { resolve, reject, timer });
      ws.send(JSON.stringify({ jsonrpc: "2.0", id, method, params }));
    });
  }

  /** Returns buffered events with seq > since, optionally filtered by type. */
  pollEvents(since = 0, types?: string[], limit = 100): BridgeEvent[] {
    return this.events
      .filter((e) => e.seq > since && (!types || types.length === 0 || types.includes(e.type)))
      .slice(-limit);
  }

  private onMessage(text: string): void {
    let msg: {
      id?: number;
      result?: unknown;
      error?: { code: number; message: string; data?: unknown };
      method?: string;
      params?: unknown;
    };
    try {
      msg = JSON.parse(text);
    } catch {
      return;
    }
    if (msg.method === "event") {
      const p = (msg.params ?? {}) as { type?: string; tick?: number; data?: unknown };
      const ev: BridgeEvent = {
        type: p.type ?? "unknown",
        tick: p.tick,
        data: p.data,
        seq: ++this.seq,
        receivedAt: new Date().toISOString(),
      };
      this.events.push(ev);
      if (this.events.length > this.opts.eventBuffer) this.events.splice(0, this.events.length - this.opts.eventBuffer);
      this.emit("event", ev);
      if (ev.type === "methods_changed") void this.refreshMethods().catch(() => undefined);
      return;
    }
    if (typeof msg.id !== "number") return;
    const p = this.pending.get(msg.id);
    if (!p) return;
    this.pending.delete(msg.id);
    clearTimeout(p.timer);
    if (msg.error) p.reject(new RpcError(msg.error.code, msg.error.message, msg.error.data));
    else p.resolve(msg.result);
  }

  private onClose(): void {
    const wasOpen = this.state === "open";
    this.state = "closed";
    for (const [id, p] of this.pending) {
      clearTimeout(p.timer);
      p.reject(new RpcError(-32003, `connection "${this.name}" closed`));
      this.pending.delete(id);
    }
    if (wasOpen) this.emit("close");
    this.scheduleReconnect();
  }

  private scheduleReconnect(): void {
    if (this.closedByUser || this.endpoint.reconnect === false) return;
    clearTimeout(this.reconnectTimer);
    const delay = this.reconnectDelayMs;
    this.reconnectDelayMs = Math.min(this.reconnectDelayMs * 2, 30_000);
    this.reconnectTimer = setTimeout(() => {
      this.connect().catch(() => undefined);
    }, delay);
    this.reconnectTimer.unref();
  }
}

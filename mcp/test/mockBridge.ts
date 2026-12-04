import { createServer, type Server as HttpServer } from "node:http";
import type { AddressInfo } from "node:net";
import { WebSocketServer, type WebSocket } from "ws";
import type { MethodInfo } from "../src/bridge.js";

type Handler = (params: Record<string, unknown>) => unknown | Promise<unknown>;

/** A tiny stand-in for the Java bridge: same auth and JSON-RPC envelope. */
export class MockBridge {
  readonly token = "test-token";
  readonly calls: { method: string; params: Record<string, unknown> }[] = [];
  private http: HttpServer;
  private wss: WebSocketServer;
  private sockets = new Set<WebSocket>();
  handlers = new Map<string, Handler>();
  methods: MethodInfo[] = [];

  constructor() {
    this.http = createServer();
    this.wss = new WebSocketServer({ noServer: true });
    this.http.on("upgrade", (req, socket, head) => {
      if (req.headers.authorization !== `Bearer ${this.token}`) {
        socket.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n");
        socket.destroy();
        return;
      }
      this.wss.handleUpgrade(req, socket, head, (ws) => this.onSocket(ws));
    });
    this.handlers.set("rpc.hello", () => ({
      protocol: 1,
      mod_version: "test",
      minecraft: "1.21.1",
      side: "client",
      mode: "singleplayer",
      scopes: ["read", "act"],
    }));
    this.handlers.set("rpc.describe", () => ({ methods: this.methods }));
  }

  async listen(): Promise<string> {
    await new Promise<void>((r) => this.http.listen(0, "127.0.0.1", r));
    return `ws://127.0.0.1:${(this.http.address() as AddressInfo).port}/allay`;
  }

  emitEvent(type: string, data: unknown) {
    for (const s of this.sockets) s.send(JSON.stringify({ jsonrpc: "2.0", method: "event", params: { type, data } }));
  }

  dropAll() {
    for (const s of this.sockets) s.terminate();
  }

  async close() {
    this.dropAll();
    this.wss.close();
    await new Promise<void>((r) => this.http.close(() => r()));
  }

  private onSocket(ws: WebSocket) {
    this.sockets.add(ws);
    ws.on("close", () => this.sockets.delete(ws));
    ws.on("message", async (raw) => {
      const msg = JSON.parse(raw.toString()) as { id: number; method: string; params: Record<string, unknown> };
      this.calls.push({ method: msg.method, params: msg.params });
      const h = this.handlers.get(msg.method);
      if (!h) {
        ws.send(JSON.stringify({ jsonrpc: "2.0", id: msg.id, error: { code: -32601, message: "Method not found" } }));
        return;
      }
      try {
        ws.send(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: await h(msg.params) }));
      } catch (e) {
        ws.send(
          JSON.stringify({ jsonrpc: "2.0", id: msg.id, error: { code: -32010, message: (e as Error).message, data: { x: 1 } } }),
        );
      }
    });
  }
}

export const method = (name: string, extra: Partial<MethodInfo> = {}): MethodInfo => ({
  name,
  description: `does ${name}`,
  scope: "read",
  params: { type: "object", properties: { x: { type: "integer" } } },
  long: false,
  allowed: true,
  ...extra,
});

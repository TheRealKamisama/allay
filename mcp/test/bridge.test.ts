import { afterEach, describe, expect, it } from "vitest";
import { BridgeConnection, RpcError } from "../src/bridge.js";
import { buildProxiedTools, toolName } from "../src/tools.js";
import { MockBridge, method } from "./mockBridge.js";

const opts = { callTimeoutS: 2, longCallTimeoutS: 5, eventBuffer: 3 };
let bridge: MockBridge;
let conn: BridgeConnection | undefined;

afterEach(async () => {
  conn?.close();
  await bridge?.close();
});

async function setup(token?: string) {
  bridge = new MockBridge();
  bridge.methods = [method("world.block"), method("action.mine", { long: true, scope: "act" }), method("admin.command", { allowed: false })];
  const url = await bridge.listen();
  conn = new BridgeConnection({ name: "local", url, token: token ?? bridge.token, reconnect: false }, opts);
  return conn;
}

describe("BridgeConnection", () => {
  it("performs hello + describe on connect", async () => {
    const c = await setup();
    await c.connect();
    expect(c.state).toBe("open");
    expect(c.hello?.mode).toBe("singleplayer");
    expect(c.methods.map((m) => m.name)).toContain("world.block");
  });

  it("rejects a wrong token with a helpful message", async () => {
    const c = await setup("nope");
    await expect(c.connect()).rejects.toThrow(/401/);
    expect(c.state).toBe("closed");
  });

  it("maps JSON-RPC errors to RpcError with data", async () => {
    const c = await setup();
    bridge.handlers.set("world.block", () => {
      throw new Error("out of reach");
    });
    await c.connect();
    const err = await c.call("world.block", { x: 1 }).catch((e) => e);
    expect(err).toBeInstanceOf(RpcError);
    expect(err.code).toBe(-32010);
    expect(err.data).toEqual({ x: 1 });
  });

  it("buffers events with sequence numbers and a size cap", async () => {
    const c = await setup();
    await c.connect();
    for (let i = 0; i < 5; i++) bridge.emitEvent("chat", { i });
    await new Promise((r) => setTimeout(r, 50));
    const all = c.pollEvents();
    expect(all).toHaveLength(3);
    expect(all[0]!.seq).toBe(3);
    expect(c.pollEvents(4)).toHaveLength(1);
    expect(c.pollEvents(0, ["damage"])).toHaveLength(0);
  });

  it("fails pending calls when the socket drops", async () => {
    const c = await setup();
    bridge.handlers.set("action.mine", () => new Promise(() => undefined));
    await c.connect();
    const p = c.call("action.mine", {});
    setTimeout(() => bridge.dropAll(), 20);
    await expect(p).rejects.toThrow(/closed/);
  });

  it("times out calls", async () => {
    const c = await setup();
    bridge.handlers.set("world.block", () => new Promise(() => undefined));
    await c.connect();
    await expect(c.call("world.block", {}, 0.1)).rejects.toThrow(/timed out/);
  });
});

describe("buildProxiedTools", () => {
  it("exposes only allowed methods, adds timeout_s to long ones", async () => {
    const c = await setup();
    await c.connect();
    const { defs, routes } = buildProxiedTools([c]);
    expect(defs.map((d) => d.name)).toEqual(["action_mine", "world_block"]);
    expect(routes.get("world_block")).toBe("world.block");
    const mine = defs.find((d) => d.name === "action_mine")!;
    expect(mine.inputSchema.properties).toHaveProperty("timeout_s");
    expect(mine.description).toMatch(/Long-running/);
    expect(defs[1]!.inputSchema.properties).not.toHaveProperty("connection");
  });

  it("sanitizes tool names", () => {
    expect(toolName("world.block")).toBe("world_block");
    expect(toolName("adapter.ae2/craft")).toBe("adapter_ae2_craft");
  });
});

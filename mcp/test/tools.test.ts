import { describe, expect, it } from "vitest";
import { ok } from "../src/tools.js";

describe("ok", () => {
  it("turns a screenshot's image into an MCP image block and keeps the rest as text", () => {
    const r = ok({ image: { data: "AAAA", mime: "image/jpeg" }, width: 960, height: 540 });
    expect(r.content[0]).toEqual({ type: "image", data: "AAAA", mimeType: "image/jpeg" });
    expect(JSON.parse((r.content[1] as { text: string }).text)).toEqual({ width: 960, height: 540 });
  });

  it("leaves other results as JSON text", () => {
    expect(ok({ image: "not an image", a: 1 }).content).toEqual([{ type: "text", text: '{"image":"not an image","a":1}' }]);
    expect(ok("plain").content).toEqual([{ type: "text", text: "plain" }]);
  });
});

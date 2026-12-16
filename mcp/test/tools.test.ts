import { describe, expect, it } from "vitest";
import { fail, ok, withAlert } from "../src/tools.js";

describe("withAlert", () => {
  it("keeps the result first and in the same block", () => {
    const r = withAlert(ok({ a: 1 }), "ALERT since your last call: ...");
    expect(r.content).toHaveLength(1);
    const [json, alert] = (r.content[0] as { text: string }).text.split("\n");
    expect(JSON.parse(json!)).toEqual({ a: 1 });
    expect(alert).toMatch(/^ALERT/);
  });

  it("keeps errors and images intact", () => {
    const e = withAlert(fail(new Error("no path")), "ALERT x");
    expect(e.isError).toBe(true);
    expect((e.content[0] as { text: string }).text).toBe("Error: no path\nALERT x");
    const s = withAlert(ok({ image: { data: "AAAA", mime: "image/png" }, width: 1 }), "ALERT x");
    expect(s.content.map((c) => c.type)).toEqual(["image", "text"]);
    expect((s.content[1] as { text: string }).text).toBe('{"width":1}\nALERT x');
  });
});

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

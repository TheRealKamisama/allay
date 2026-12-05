import { describe, expect, it } from "vitest";
import { Alerts } from "../src/alerts.js";

const ev = (type: string, data: unknown, seq = 1) => ({ type, data, seq, receivedAt: "" });

describe("Alerts", () => {
  it("is silent without urgent events", () => {
    const a = new Alerts();
    a.add("local", ev("chat", { text: "hi" }));
    expect(a.take()).toBeUndefined();
  });

  it("folds repeated damage into one line and clears", () => {
    const a = new Alerts();
    for (let i = 0; i < 3; i++) a.add("local", ev("damage", { amount: 2, health: 14 - 2 * i, source: "drown" }));
    a.add("local", ev("low_air", { air: 80, max: 300 }));
    const t = a.take()!;
    expect(t).toContain("took 6 damage (drown x3), health now 10/20");
    expect(t).toContain("air low (80/300)");
    expect(a.take()).toBeUndefined();
  });

  it("reports death first", () => {
    const a = new Alerts();
    a.add("local", ev("damage", { amount: 3, health: 0, source: "drown" }));
    a.add("local", ev("death", {}));
    expect(a.take()).toMatch(/^ALERT since your last call: you DIED/);
  });
});

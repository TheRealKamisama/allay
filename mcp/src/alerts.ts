import type { BridgeEvent } from "./bridge.js";

/**
 * Urgent happenings (damage, low air, death) collected between tool calls, so the next tool result can carry a short
 * alert. An agent that is busy planning or crafting then learns it is drowning without polling allay_events.
 */
export class Alerts {
  private damage = 0;
  private hits = 0;
  private sources = new Map<string, number>();
  private health?: number;
  private lowAir?: { air: number; max: number };
  private died = false;
  private connection = "";

  add(connection: string, ev: BridgeEvent): void {
    const d = (ev.data ?? {}) as Record<string, unknown>;
    if (ev.type === "damage") {
      this.damage += Number(d.amount ?? 0);
      this.hits++;
      const src = typeof d.source === "string" ? d.source : "unknown";
      this.sources.set(src, (this.sources.get(src) ?? 0) + 1);
      if (typeof d.health === "number") this.health = d.health;
    } else if (ev.type === "low_air") {
      this.lowAir = { air: Number(d.air ?? 0), max: Number(d.max ?? 300) };
    } else if (ev.type === "death") {
      this.died = true;
    } else {
      return;
    }
    this.connection = connection;
  }

  /** The alert text for everything since the last call, or undefined; clears the state. */
  take(): string | undefined {
    if (!this.hits && !this.lowAir && !this.died) return undefined;
    const parts: string[] = [];
    if (this.died) parts.push("you DIED (screen_get shows the Respawn button)");
    if (this.hits) {
      const by = [...this.sources].map(([s, n]) => (n > 1 ? `${s} x${n}` : s)).join(", ");
      const hp = this.health !== undefined ? `, health now ${Math.round(this.health * 10) / 10}/20` : "";
      parts.push(`took ${Math.round(this.damage * 10) / 10} damage (${by})${hp}`);
    }
    if (this.lowAir && !this.died) parts.push(`air low (${this.lowAir.air}/${this.lowAir.max}): get your head above water`);
    const where = this.connection && this.connection !== "local" ? ` [${this.connection}]` : "";
    this.damage = 0;
    this.hits = 0;
    this.sources.clear();
    this.health = undefined;
    this.lowAir = undefined;
    this.died = false;
    return `ALERT since your last call${where}: ${parts.join("; ")}. Details: allay_events.`;
  }
}

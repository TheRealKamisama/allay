import { describe, expect, it } from "vitest";
import { planCraft, type RecipeView } from "../src/planner.js";

const R = (id: string, type: string, result: [string, number], ingredients: (string[] | string)[], grid?: [number, number]): RecipeView => ({
  id,
  type,
  result: { id: result[0], count: result[1] },
  ingredients: ingredients.map((i) => (typeof i === "string" ? { items: [], tag: i } : { items: i })),
  grid: grid ? { w: grid[0], h: grid[1] } : undefined,
});

const recipes: RecipeView[] = [
  R("minecraft:oak_planks", "minecraft:crafting", ["minecraft:oak_planks", 4], [["minecraft:oak_log"]], [1, 1]),
  R("minecraft:stick", "minecraft:crafting", ["minecraft:stick", 4], ["minecraft:planks", "minecraft:planks"], [1, 2]),
  R("minecraft:iron_ingot_from_smelting", "minecraft:smelting", ["minecraft:iron_ingot", 1], [["minecraft:raw_iron"]]),
  R("minecraft:iron_ingot_from_nuggets", "minecraft:crafting", ["minecraft:iron_ingot", 1], Array(9).fill(["minecraft:iron_nugget"]), [3, 3]),
  R("minecraft:iron_block", "minecraft:crafting", ["minecraft:iron_block", 1], Array(9).fill(["minecraft:iron_ingot"]), [3, 3]),
  // Cycle: ingot <- block
  R("minecraft:iron_ingot_from_block", "minecraft:crafting", ["minecraft:iron_ingot", 9], [["minecraft:iron_block"]], [1, 1]),
  R(
    "minecraft:iron_pickaxe",
    "minecraft:crafting",
    ["minecraft:iron_pickaxe", 1],
    [["minecraft:iron_ingot"], ["minecraft:iron_ingot"], ["minecraft:iron_ingot"], ["minecraft:stick"], ["minecraft:stick"]],
    [3, 3],
  ),
  R("mekanism:enriching/x", "mekanism:enriching", ["mekanism:enriched_iron", 1], [["minecraft:iron_ingot"]]),
];

const sources = (inventory: { id: string; count: number }[] = []) => ({
  recipesFor: async (item: string) => recipes.filter((r) => r.result?.id === item),
  inventory: async () => inventory,
  tagItems: async (tag: string) => (tag === "minecraft:planks" ? ["minecraft:birch_planks", "minecraft:oak_planks"] : []),
});

const req = (item: string, count = 1) => ({ item, count, maxDepth: 8, preferTypes: ["minecraft:crafting", "minecraft:smelting"] });

describe("planCraft", () => {
  it("expands a full tree from nothing and reports raw materials", async () => {
    const plan = await planCraft(sources(), req("minecraft:iron_pickaxe"));
    expect(plan.complete).toBe(false);
    expect(plan.steps.at(-1)).toMatchObject({ item: "minecraft:iron_pickaxe", station: "crafting_table", crafts: 1 });
    const missing = Object.fromEntries(plan.missing.map((m) => [m.item, m.count]));
    // Nuggets (27) and the block route (cycle) both lose to smelting 3 raw iron.
    expect(missing["minecraft:raw_iron"]).toBe(3);
    expect(missing["minecraft:iron_block"]).toBeUndefined();
    // Sticks come from the craftable plank option, so the raw material is logs.
    expect(missing["minecraft:oak_log"]).toBe(1);
  });

  it("uses the inventory and the preferred recipe type", async () => {
    const plan = await planCraft(sources([{ id: "minecraft:raw_iron", count: 3 }, { id: "minecraft:oak_planks", count: 2 }]), {
      ...req("minecraft:iron_pickaxe"),
      preferTypes: ["minecraft:smelting", "minecraft:crafting"],
    });
    expect(plan.complete).toBe(true);
    const smelt = plan.steps.find((s) => s.item === "minecraft:iron_ingot")!;
    expect(smelt).toMatchObject({ station: "furnace", crafts: 3 });
    expect(plan.from_inventory).toEqual(
      expect.arrayContaining([
        { item: "minecraft:raw_iron", count: 3 },
        { item: "minecraft:oak_planks", count: 2 },
      ]),
    );
    expect(plan.notes.join(" ")).toMatch(/fuel/);
  });

  it("does not loop on reversible recipes and reuses surplus", async () => {
    const plan = await planCraft(sources([{ id: "minecraft:oak_log", count: 1 }]), req("minecraft:stick", 8));
    // 8 sticks = 2 crafts needing 4 planks = 1 log
    expect(plan.complete).toBe(true);
    const planks = plan.steps.find((s) => s.item === "minecraft:oak_planks")!;
    expect(planks.crafts).toBe(1);
    expect(plan.steps.at(-1)).toMatchObject({ item: "minecraft:stick", crafts: 2, station: "inventory" });
  });

  it("marks modded machine steps with their recipe type as station", async () => {
    const plan = await planCraft(sources([{ id: "minecraft:iron_ingot", count: 1 }]), req("mekanism:enriched_iron"));
    expect(plan.steps[0]).toMatchObject({ station: "mekanism:enriching" });
    expect(plan.notes.join(" ")).toMatch(/machine/);
  });
});

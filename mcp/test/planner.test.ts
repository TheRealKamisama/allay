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

  it("gathers a block instead of crafting it through loops and deep mod chains (seen in OceanBlock 2)", async () => {
    const pack: RecipeView[] = [
      // A mod's "uncraft" ranks first (one ingredient) but needs an item made only from the table itself.
      R("cotas:uncraft_crafting_table", "minecraft:crafting", ["minecraft:crafting_table", 1], [["cotas:crafting_table"]], [1, 1]),
      R("cotas:crafting_table", "minecraft:crafting", ["cotas:crafting_table", 1], [["minecraft:crafting_table"], ["minecraft:stick"]], [1, 2]),
      R("minecraft:crafting_table", "minecraft:crafting", ["minecraft:crafting_table", 1], Array(4).fill("minecraft:planks"), [2, 2]),
      R("fd:cutting/oak_sign", "farmersdelight:cutting", ["minecraft:oak_planks", 1], [["minecraft:oak_sign"]]),
      R("minecraft:oak_sign", "minecraft:crafting", ["minecraft:oak_sign", 3], [...Array(6).fill(["minecraft:oak_planks"]), ["minecraft:stick"]], [3, 3]),
      R("minecraft:oak_planks", "minecraft:crafting", ["minecraft:oak_planks", 4], [["minecraft:oak_log"]], [1, 1]),
      // Chipped: a log from "the log or its chipped variant", which must not count as a way to make the log.
      R("chipped:log_from_chipped", "minecraft:stonecutting", ["minecraft:oak_log", 1], [["minecraft:oak_log", "chipped:oak_log"]]),
      R("chipped:chipped_log", "minecraft:stonecutting", ["chipped:oak_log", 1], [["minecraft:oak_log"]]),
      R("chipped:log_from_flowering", "minecraft:stonecutting", ["minecraft:oak_log", 1], [["chipped:flowering_oak_log"]]),
      // Logs from Mystical Agriculture essence, whose chain never bottoms out.
      R("ma:oak_log", "minecraft:crafting", ["minecraft:oak_log", 16], [["ma:wood_essence"]], [1, 1]),
      R("ma:wood_essence", "minecraft:crafting", ["ma:wood_essence", 1], [["ma:essence_b"]], [1, 1]),
      R("ma:essence_b", "minecraft:crafting", ["ma:essence_b", 1], [["ma:wood_essence"]], [1, 1]),
    ];
    const blocks = new Set(["chipped:flowering_oak_log", "minecraft:oak_log", "minecraft:oak_planks", "minecraft:oak_sign", "minecraft:crafting_table"]);
    const plan = await planCraft(
      {
        recipesFor: async (item: string) => pack.filter((r) => r.result?.id === item),
        inventory: async () => [],
        tagItems: async () => ["minecraft:oak_planks"],
        isBlock: async (item: string) => blocks.has(item),
      },
      req("minecraft:crafting_table"),
    );
    expect(plan.steps.map((s) => s.recipe)).toEqual(["minecraft:oak_planks", "minecraft:crafting_table"]);
    expect(plan.missing).toEqual([{ item: "minecraft:oak_log", count: 1, reason: "gather" }]);
  });

  it("finds the campfire route to cast iron through the iron chunks the player holds (seen in OceanBlock 2)", async () => {
    const N = (n: number, item: string) => Array(n).fill([item]);
    const pack: RecipeView[] = [
      // Ranked first, all dead ends: another mod's ingot, the storage block, nuggets made from the ingot.
      R("ftb:cast_iron_convertion", "minecraft:crafting", ["ftbstuff:cast_iron_ingot", 1], [["nautec:cast_iron_ingot"]], [1, 1]),
      R("ftbstuff:cast_iron_ingot_from_block", "minecraft:crafting", ["ftbstuff:cast_iron_ingot", 9], [["ftbstuff:cast_iron_block"]], [1, 1]),
      R("ftbstuff:cast_iron_block", "minecraft:crafting", ["ftbstuff:cast_iron_block", 1], N(9, "ftbstuff:cast_iron_ingot"), [3, 3]),
      R("ftbstuff:cast_iron_ingot_from_nugget", "minecraft:crafting", ["ftbstuff:cast_iron_ingot", 1], N(9, "ftbstuff:cast_iron_nugget"), [3, 3]),
      R("ftbstuff:cast_iron_nugget", "minecraft:crafting", ["ftbstuff:cast_iron_nugget", 9], [["ftbstuff:cast_iron_ingot"]], [1, 1]),
      R("ftb:smelting/cast_iron_ingot", "minecraft:smelting", ["ftbstuff:cast_iron_ingot", 1], [["mekanism:enriched_iron"]]),
      R("enderio:alloy/cast_iron_ingot", "enderio:alloy_smelting", ["ftbstuff:cast_iron_ingot", 1], [["mekanism:enriched_iron"]]),
      R("ftbstuff:cast_iron_ingot_from_campfire", "minecraft:campfire_cooking", ["ftbstuff:cast_iron_ingot", 1], [["minecraft:iron_ingot"]]),
      // Iron ingots: one-ingredient conversions first, then ore (absent from this pack), then nuggets from chunks.
      R("minecraft:iron_ingot_from_iron_block", "minecraft:crafting", ["minecraft:iron_ingot", 9], [["minecraft:iron_block"]], [1, 1]),
      R("minecraft:iron_block", "minecraft:crafting", ["minecraft:iron_block", 1], N(9, "minecraft:iron_ingot"), [3, 3]),
      R("ma:iron_ingot", "minecraft:crafting", ["minecraft:iron_ingot", 4], N(8, "ma:iron_essence"), [3, 3]),
      R("ma:iron_essence", "minecraft:crafting", ["ma:iron_essence", 1], [["ma:iron_seeds"]], [1, 1]),
      R("ma:iron_seeds", "minecraft:crafting", ["ma:iron_seeds", 1], [["ma:iron_essence"]], [1, 1]),
      R("hn:iron_ingot", "minecraft:crafting", ["minecraft:iron_ingot", 1], [["hn:prediction"]], [1, 1]),
      R("kjs:iron_ingot", "minecraft:smelting", ["minecraft:iron_ingot", 1], [["minecraft:iron_ore"]]),
      R("minecraft:iron_ingot_from_nuggets", "minecraft:crafting", ["minecraft:iron_ingot", 1], N(9, "minecraft:iron_nugget"), [3, 3]),
      R("ftb:smelting/nugget/iron", "minecraft:smelting", ["minecraft:iron_nugget", 1], [["ftbmaterials:iron_chunk"]]),
    ];
    const blocks = new Set(["ftbstuff:cast_iron_block", "minecraft:iron_block", "minecraft:iron_ore"]);
    const plan = await planCraft(
      {
        recipesFor: async (item: string) => pack.filter((r) => r.result?.id === item),
        inventory: async () => [{ id: "ftbmaterials:iron_chunk", count: 3 }],
        tagItems: async () => [],
        isBlock: async (item: string) => blocks.has(item),
      },
      req("ftbstuff:cast_iron_ingot"),
    );
    expect(plan.steps.map((s) => s.recipe)).toEqual([
      "ftb:smelting/nugget/iron",
      "minecraft:iron_ingot_from_nuggets",
      "ftbstuff:cast_iron_ingot_from_campfire",
    ]);
    expect(plan.missing).toEqual([{ item: "ftbmaterials:iron_chunk", count: 6, reason: "no_recipe" }]);
  });

  it("keeps a real craft of a block over gathering the block", async () => {
    const anvil = R("minecraft:anvil", "minecraft:crafting", ["minecraft:anvil", 1], [["minecraft:iron_block"], ["minecraft:iron_ingot"]], [3, 3]);
    const plan = await planCraft(
      {
        ...sources(),
        recipesFor: async (item: string) => [...recipes, anvil].filter((r) => r.result?.id === item),
        isBlock: async (i: string) => i === "minecraft:iron_block",
      },
      req("minecraft:anvil"),
    );
    expect(plan.steps.map((s) => s.recipe)).toContain("minecraft:iron_block");
    expect(plan.missing.find((m) => m.item === "minecraft:iron_block")).toBeUndefined();
  });

  it("prefers vanilla tag members, gathers ores, and takes the shorter of equal routes", async () => {
    const rs: RecipeView[] = [
      R("m:planks", "minecraft:crafting", ["minecraft:oak_planks", 4], ["minecraft:logs"], [1, 1]),
      R("m:infuser", "minecraft:crafting", ["mekanism:metallurgic_infuser", 1], [["minecraft:oak_planks"], ["mekanism:ingot_osmium"]], [2, 1]),
      R("m:osmium", "minecraft:smelting", ["mekanism:ingot_osmium", 1], [["mekanism:osmium_ore"]]),
      // Two routes to a copper ingot that cost the same raw material: one step, or two.
      R("m:copper_from_block", "minecraft:crafting", ["minecraft:copper_ingot", 9], [["minecraft:copper_block"]], [1, 1]),
      R("m:copper_block_smelt", "minecraft:smelting", ["minecraft:copper_block", 1], [["minecraft:raw_copper_block"]]),
      R("m:copper_block", "minecraft:crafting", ["minecraft:copper_block", 1], Array(9).fill(["minecraft:copper_ingot"]), [3, 3]),
      R("m:copper_smelt", "minecraft:smelting", ["minecraft:copper_ingot", 1], [["minecraft:raw_copper"]]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [],
      tagItems: async (tag: string) => (tag === "minecraft:logs" ? ["vinery:apple_log", "minecraft:oak_log"] : []),
      isBlock: async (item: string) => item.endsWith("_ore") || item.endsWith("_log") || item.endsWith("_block"),
    };
    const plan = await planCraft(src, req("mekanism:metallurgic_infuser"));
    const missing = Object.fromEntries(plan.missing.map((m) => [m.item, m]));
    expect(missing["minecraft:oak_log"]).toBeDefined();
    expect(missing["vinery:apple_log"]).toBeUndefined();
    expect(missing["mekanism:osmium_ore"]?.reason).toBe("gather");
    const copper = await planCraft(src, req("minecraft:copper_ingot"));
    expect(copper.missing.map((m) => m.item)).toEqual(["minecraft:raw_copper"]);
  });

  it("reuses a tool the grid gives back and digs up clay rather than machining it", async () => {
    const hammerDust = R("m:silver_dust", "minecraft:crafting", ["ie:dust_silver", 1], [["ie:ore_silver"], ["ie:hammer"]], [2, 1]);
    hammerDust.ingredients[1]!.kept = true;
    const rs: RecipeView[] = [
      hammerDust,
      R("m:hammer", "minecraft:crafting", ["ie:hammer", 1], [["minecraft:iron_ingot"], ["minecraft:string"], ["minecraft:stick"]], [3, 3]),
      R("m:electrum", "minecraft:smelting", ["ie:ingot_electrum", 1], [["ie:dust_silver"]]),
      R("m:brick", "minecraft:smelting", ["minecraft:brick", 1], [["minecraft:clay_ball"]]),
      R("m:clay_ball", "botania:mana_infusion", ["minecraft:clay_ball", 4], [["minecraft:clay"]]),
      R("m:clay", "minecraft:crafting", ["minecraft:clay", 1], Array(4).fill(["minecraft:clay_ball"]), [2, 2]),
      R("m:clay_from_dirt", "nc:fluid_infuser", ["minecraft:clay", 1], [["minecraft:dirt"]]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [{ id: "ie:hammer", count: 1 }],
      tagItems: async () => [],
      isBlock: async (item: string) => ["ie:ore_silver", "minecraft:clay", "minecraft:dirt"].includes(item),
    };
    const electrum = await planCraft(src, req("ie:ingot_electrum", 4));
    expect(electrum.steps.map((s) => s.item)).not.toContain("ie:hammer");
    expect(electrum.missing.map((m) => [m.item, m.count])).toEqual([["ie:ore_silver", 4]]);
    const brick = await planCraft(src, req("minecraft:brick", 8));
    // Clay balls only come from a Botania machine here: a vanilla item, so dig up clay for them.
    expect(brick.missing.map((m) => [m.item, m.reason])).toEqual([["minecraft:clay_ball", "gather"]]);
    expect(brick.machines ?? []).toEqual([]);
  });

  it("weighs a storage block as what it holds", async () => {
    const rs: RecipeView[] = [
      R("m:nickel_from_block", "minecraft:crafting", ["ie:ingot_nickel", 9], [["ie:storage_nickel"]], [1, 1]),
      R("m:ie_block", "minecraft:crafting", ["ie:storage_nickel", 1], Array(9).fill(["ie:ingot_nickel"]), [3, 3]),
      R("m:ie_block_from_slabs", "minecraft:crafting", ["ie:storage_nickel", 1], [["ie:slab_nickel"], ["ie:slab_nickel"]], [1, 2]),
      R("m:slabs", "minecraft:crafting", ["ie:slab_nickel", 6], Array(3).fill(["nc:nickel_block"]), [3, 1]),
      R("m:nc_block", "minecraft:crafting", ["nc:nickel_block", 1], Array(9).fill(["nc:nickel_ingot"]), [3, 3]),
      R("m:nickel_smelt", "minecraft:smelting", ["ie:ingot_nickel", 1], [["ie:raw_nickel"]]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [],
      tagItems: async () => [],
      isBlock: async (item: string) => item.includes("block") || item.includes("storage") || item.includes("slab"),
      isStorageBlock: async (item: string) => item.includes("block") || item.includes("storage"),
    };
    const plan = await planCraft(src, req("ie:ingot_nickel", 4));
    expect(plan.missing.map((m) => [m.item, m.count])).toEqual([["ie:raw_nickel", 4]]);
  });

  it("keeps a real recipe for a block that leaves one item to find", async () => {
    const rs: RecipeView[] = [
      R("m:dynamo", "minecraft:crafting", ["ie:dynamo", 1], [["ie:coil_lv"], ["minecraft:iron_ingot"]], [1, 2]),
      R("m:coil", "minecraft:crafting", ["ie:coil_lv", 1], [["ie:wire_copper"], ["minecraft:stick"]], [1, 2]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [{ id: "minecraft:stick", count: 4 }, { id: "minecraft:iron_ingot", count: 4 }],
      tagItems: async () => [],
      isBlock: async (item: string) => item === "ie:coil_lv",
    };
    const plan = await planCraft(src, req("ie:dynamo"));
    expect(plan.steps.map((s) => s.item)).toEqual(["ie:coil_lv", "ie:dynamo"]);
    expect(plan.missing.map((m) => m.item)).toEqual(["ie:wire_copper"]);
  });

  it("prefers the item's own mod's recipe among equals", async () => {
    const rs: RecipeView[] = [
      R("vinery:oak_planks_from_apple_log", "minecraft:crafting", ["minecraft:oak_planks", 4], [["vinery:apple_log"]], [1, 1]),
      R("minecraft:oak_planks", "minecraft:crafting", ["minecraft:oak_planks", 4], [["minecraft:oak_log"]], [1, 1]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [],
      tagItems: async () => [],
      isBlock: async (item: string) => item.endsWith("_log"),
    };
    const plan = await planCraft(src, req("minecraft:oak_planks", 4));
    expect(plan.missing.map((m) => m.item)).toEqual(["minecraft:oak_log"]);
  });

  it("passes over a recipe the grid overrides with another one", async () => {
    const mixed = R("quark:mixed_chest_wood", "minecraft:crafting", ["minecraft:chest", 4], [["minecraft:oak_log"]], [1, 1]);
    mixed.shadowed_by = { recipe: "quark:oak_chest_wood", makes: "quark:oak_chest" };
    const rs: RecipeView[] = [
      mixed,
      R("minecraft:chest", "minecraft:crafting", ["minecraft:chest", 1], [["minecraft:oak_planks"]], [1, 1]),
      R("minecraft:oak_planks", "minecraft:crafting", ["minecraft:oak_planks", 4], [["minecraft:oak_log"]], [1, 1]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [{ id: "minecraft:oak_log", count: 8 }],
      tagItems: async () => [],
    };
    const plan = await planCraft(src, req("minecraft:chest"));
    expect(plan.steps.map((s) => s.recipe)).toEqual(["minecraft:oak_planks", "minecraft:chest"]);
  });

  it("plans the fluids a machine takes, in mB, through the machines that make them", async () => {
    const fluidRecipe = (id: string, type: string, result: [string, number, boolean?], items: string[][], other: object[]): RecipeView => ({
      id,
      type,
      result: { id: result[0], count: result[1], ...(result[2] ? { fluid: true } : {}) },
      ingredients: items.map((i) => ({ items: i })),
      other_inputs: other,
    });
    const rs: RecipeView[] = [
      fluidRecipe("ie:bottling/duroplast_plate", "ie:bottling_machine", ["ie:plate_duroplast", 1], [["ie:mold_plate"]],
        [{ fluid: "ie:phenolic_resin", tag: "c:phenolic_resin", amount: 250 }]),
      fluidRecipe("ie:refinery/resin", "ie:refinery", ["ie:phenolic_resin", 8, true], [],
        [{ fluid: "ie:acetaldehyde", amount: 12 }, { fluid: "ie:creosote", amount: 8 }]),
      // Ethanol from three mods; only IE's is made here.
      fluidRecipe("ie:refinery/acetaldehyde", "ie:refinery", ["ie:acetaldehyde", 8, true], [],
        [{ fluid: "pneumaticcraft:ethanol", alternatives: ["pneumaticcraft:ethanol", "ie:ethanol"], amount: 8 }]),
      fluidRecipe("ie:fermenter/sugar_cane", "ie:fermenter", ["ie:ethanol", 80, true], [["minecraft:sugar_cane"]], []),
      fluidRecipe("m:wet_sponge", "m:soaker", ["m:wet_sponge", 1], [["m:sponge"]], [{ fluid: "minecraft:water", amount: 1000 }]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      // A bucket of creosote: the item, and its 1000 mB.
      inventory: async () => [
        { id: "ie:mold_plate", count: 1 },
        { id: "ie:creosote_bucket", count: 1 },
        { id: "ie:creosote", count: 1000 },
        { id: "minecraft:sugar_cane", count: 64 },
        { id: "m:sponge", count: 1 },
      ],
      tagItems: async () => [],
      fluids: ["ie:creosote"],
    };
    const plan = await planCraft(src, req("ie:plate_duroplast"));
    expect(plan.complete).toBe(true);
    const step = (r: string) => plan.steps.find((s) => s.recipe === r)!;
    expect(step("ie:refinery/resin").crafts).toBe(32); // 250 mB at 8 per run
    expect(step("ie:refinery/resin").fluid).toBe(true);
    expect(step("ie:refinery/acetaldehyde").crafts).toBe(48); // 384 mB
    expect(step("ie:fermenter/sugar_cane").crafts).toBe(5); // 384 mB at 80 per cane
    expect(step("ie:bottling/duroplast_plate").inputs).toContainEqual({ item: "ie:phenolic_resin", count: 250, fluid: true });
    expect(step("ie:bottling/duroplast_plate").also_needs).toBeUndefined();
    expect(plan.from_inventory).toContainEqual({ item: "ie:creosote", count: 256 });

    // Water has no recipe: gathered, in mB.
    const wet = await planCraft(src, req("m:wet_sponge"));
    expect(wet.missing).toEqual([{ item: "minecraft:water", count: 1000, reason: "gather", fluid: true }]);
  });

  it("never gathers a block its own mod crafts, and names what blocks the route instead", async () => {
    // drill <- heavy engineering (a block) <- steel ingots, which only loop with the steel block here.
    const rs: RecipeView[] = [
      R("ie:drill", "minecraft:crafting", ["ie:drill", 1], [["ie:heavy_engineering"], ["minecraft:stick"]], [1, 2]),
      R("ie:heavy_engineering", "minecraft:crafting", ["ie:heavy_engineering", 4], [["ie:ingot_steel"], ["ie:ingot_steel"], ["ie:ingot_steel"], ["ie:ingot_steel"]], [2, 2]),
      R("ie:ingot_steel_from_block", "minecraft:crafting", ["ie:ingot_steel", 9], [["ie:storage_steel"]], [1, 1]),
      R("ie:storage_steel", "minecraft:crafting", ["ie:storage_steel", 1], Array(9).fill(["ie:ingot_steel"]), [3, 3]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [{ id: "minecraft:stick", count: 1 }],
      tagItems: async () => [],
      isBlock: async (item: string) => item === "ie:heavy_engineering" || item === "ie:storage_steel",
    };
    const plan = await planCraft(src, req("ie:drill"));
    expect(plan.missing.map((m) => m.item)).not.toContain("ie:heavy_engineering");
    expect(plan.steps.map((s) => s.recipe)).toContain("ie:heavy_engineering");
  });

  it("among a tag's equal members, takes the recipe's own mod's", async () => {
    const rs: RecipeView[] = [
      R("ie:plate_silver", "minecraft:crafting", ["ie:plate_silver", 1], [["nc:silver_ingot", "ie:ingot_silver"]], [1, 1]),
      R("nc:silver_ingot", "minecraft:smelting", ["nc:silver_ingot", 1], [["nc:silver_ore"]]),
      // Fluid-only (NuclearCraft's ingot former): not "made from what is held" when the fluid is not held.
      { id: "nc:ingot_former", type: "nc:ingot_former", result: { id: "nc:silver_ingot", count: 1 }, ingredients: [],
        other_inputs: [{ fluid: "nc:silver", amount: 144 }] },
      R("ie:ingot_silver", "minecraft:smelting", ["ie:ingot_silver", 1], [["ie:ore_silver"]]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [],
      tagItems: async () => [],
    };
    const plan = await planCraft(src, req("ie:plate_silver"));
    expect(plan.steps.at(-1)!.inputs).toEqual([{ item: "ie:ingot_silver", count: 1 }]);
  });

  it("deep in a tree, smelts the ore rather than unpacking a storage block", async () => {
    // a <- b <- c <- d <- silver ingot: past the depth where several recipes are tried.
    const rs: RecipeView[] = [
      R("m:a", "minecraft:crafting", ["m:a", 1], [["m:b"]], [1, 1]),
      R("m:b", "minecraft:crafting", ["m:b", 1], [["m:c"]], [1, 1]),
      R("m:c", "minecraft:crafting", ["m:c", 1], [["m:d"]], [1, 1]),
      R("m:d", "minecraft:crafting", ["m:d", 1], [["ie:ingot_silver"]], [1, 1]),
      R("ie:ingot_silver_from_block", "minecraft:crafting", ["ie:ingot_silver", 9], [["ie:storage_silver"]], [1, 1]),
      R("ie:ingot_silver", "minecraft:smelting", ["ie:ingot_silver", 1], [["ie:ore_silver"]]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [],
      tagItems: async () => [],
      isBlock: async (item: string) => item.includes("ore") || item.includes("storage"),
    };
    const plan = await planCraft(src, req("m:a"));
    expect(plan.missing.map((m) => m.item)).toEqual(["ie:ore_silver"]);
  });

  it("fills a bucket with a fluid the plan makes", async () => {
    const rs: RecipeView[] = [
      R("ie:treated_wood", "minecraft:crafting", ["ie:treated_wood", 8], [...Array(8).fill(["minecraft:oak_planks"]), ["ie:creosote_bucket"]], [3, 3]),
      { id: "ie:cokeoven/coke", type: "ie:coke_oven", result: { id: "ie:creosote", count: 500, fluid: true },
        ingredients: [{ items: ["minecraft:coal"], count: 16 }] },
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [{ id: "minecraft:oak_planks", count: 8 }, { id: "minecraft:coal", count: 32 }, { id: "minecraft:bucket", count: 1 }],
      tagItems: async () => [],
      containedFluid: async (item: string) => (item === "ie:creosote_bucket" ? { fluid: "ie:creosote", amount: 1000, empty: "minecraft:bucket" } : null),
    };
    const plan = await planCraft(src, req("ie:treated_wood", 8));
    expect(plan.complete).toBe(true);
    expect(plan.steps.map((s) => s.recipe)).toEqual(["ie:cokeoven/coke", "fill", "ie:treated_wood"]);
    expect(plan.steps[0]!.crafts).toBe(2); // 1000 mB at 500 per run
    expect(plan.steps[1]!.inputs).toEqual([{ item: "ie:creosote", count: 1000, fluid: true }, { item: "minecraft:bucket", count: 1 }]);
    expect(plan.machines).toEqual(["ie:coke_oven"]);
  });

  it("mines raw ore that only packs and unpacks", async () => {
    const rs: RecipeView[] = [
      R("ie:dust_silver", "minecraft:crafting", ["ie:dust_silver", 1], [["ie:raw_silver"], ["ie:hammer"]], [1, 2]),
      R("ie:raw_silver_from_block", "minecraft:crafting", ["ie:raw_silver", 9], [["ie:raw_silver_block"]], [1, 1]),
      R("ie:raw_silver_block", "minecraft:crafting", ["ie:raw_silver_block", 1], Array(9).fill(["ie:raw_silver"]), [3, 3]),
      { id: "eio:sag_milling/silver_ore", type: "enderio:sag_milling", result: { id: "ie:raw_silver", count: 1 }, ingredients: [{ items: ["ie:ore_silver"] }] },
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [{ id: "ie:hammer", count: 1 }],
      tagItems: async () => [],
    };
    const plan = await planCraft(src, req("ie:dust_silver"));
    expect(plan.missing).toEqual([{ item: "ie:raw_silver", count: 1, reason: "gather" }]);
    expect(plan.steps.map((s) => s.recipe)).toEqual(["ie:dust_silver"]);
  });

  it("deep in a tree, takes the recipe whose ingredients are at hand", async () => {
    // a <- b <- c <- d <- stick: past the depth where several recipes are tried.
    const rs: RecipeView[] = [
      R("m:a", "minecraft:crafting", ["m:a", 1], [["m:b"]], [1, 1]),
      R("m:b", "minecraft:crafting", ["m:b", 1], [["m:c"]], [1, 1]),
      R("m:c", "minecraft:crafting", ["m:c", 1], [["m:d"]], [1, 1]),
      R("m:d", "minecraft:crafting", ["m:d", 1], [["minecraft:stick"]], [1, 1]),
      R("minecraft:stick_from_witch_hazel_branch", "minecraft:crafting", ["minecraft:stick", 1], [["bwg:witch_hazel_branch"]], [1, 1]),
      R("minecraft:stick", "minecraft:crafting", ["minecraft:stick", 4], [["minecraft:oak_planks"], ["minecraft:oak_planks"]], [1, 2]),
    ];
    const src = {
      recipesFor: async (item: string) => rs.filter((r) => r.result?.id === item),
      inventory: async () => [{ id: "minecraft:oak_planks", count: 8 }],
      tagItems: async () => [],
    };
    const plan = await planCraft(src, req("m:a"));
    expect(plan.complete).toBe(true);
    expect(plan.steps[0]!.recipe).toBe("minecraft:stick");
  });
});

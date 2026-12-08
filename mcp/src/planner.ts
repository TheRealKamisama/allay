/**
 * Deterministic crafting-tree planner. LLMs are measurably worse than a solver at recipe planning, so the
 * agent gets a ready step list instead of having to expand trees itself.
 *
 * The planner only needs three data sources, which makes it testable without a game:
 *  - recipesFor(item): recipes whose result is `item` (shape produced by the mod's `recipes.for`)
 *  - inventory(): what the player already has
 *  - tagItems(tag): fallback when an ingredient is given only as a tag
 */

export interface RecipeIngredient {
  /** Acceptable item ids for this slot. */
  items: string[];
  tag?: string;
  /** Items consumed by this ingredient slot (default 1). */
  count?: number;
  /** A tool the crafting grid gives back (the Engineer's Hammer): one serves every craft and remains afterwards. */
  kept?: boolean;
}

export interface RecipeView {
  id: string;
  type: string;
  /** Another recipe the crafting grid picks for these ingredients (crafting this one gives its item instead). */
  shadowed_by?: { recipe: string; makes: string };
  ingredients: RecipeIngredient[];
  /** count is in mB when fluid is true. */
  result?: { id: string; count: number; fluid?: boolean } | null;
  grid?: { w: number; h: number };
  /** Non-item inputs of a modded machine recipe (chemicals, fluids). */
  other_inputs?: unknown[];
}

export interface PlannerSources {
  recipesFor(item: string): Promise<RecipeView[]>;
  inventory(): Promise<{ id: string; count: number }[]>;
  tagItems(tag: string): Promise<string[]>;
  /** Whether the item places a block (so it can usually be found and mined). Optional: without it, nothing is. */
  isBlock?(item: string): Promise<boolean>;
  /** Whether the item is a storage block (tag c:storage_blocks/...): gathering one counts as gathering what it holds. */
  isStorageBlock?(item: string): Promise<boolean>;
  /** Ids among inventory() that are fluids held in containers (counts in mB). */
  fluids?: string[];
  /** For a filled container item (a bucket of creosote): its fluid, amount and empty container. */
  containedFluid?(item: string): Promise<{ fluid: string; amount: number; empty?: string } | null>;
}

export interface PlanRequest {
  item: string;
  count: number;
  maxDepth: number;
  preferTypes: string[];
}

export interface PlanStep {
  item: string;
  recipe: string;
  type: string;
  /** Where to perform it: inventory (2x2), crafting_table, furnace-like, or the recipe type (a modded machine). */
  station: string;
  crafts: number;
  produces: number;
  /** Fluid inputs have fluid: true and count in mB. */
  inputs: { item: string; count: number; fluid?: boolean }[];
  /** Per craft: chemicals and the like the machine also consumes (not items, not fluids the plan makes). */
  also_needs?: unknown[];
  /** The step makes a fluid: crafts and produces are in mB of it. */
  fluid?: boolean;
}

export interface Plan {
  target: { item: string; count: number };
  complete: boolean;
  steps: PlanStep[];
  /** Raw materials that must be gathered (no recipe, or depth limit reached). */
  missing: { item: string; count: number; reason: string }[];
  from_inventory: { item: string; count: number }[];
  alternatives: { recipe: string; type: string }[];
  /** Modded machines the steps run in (each is something to build first). */
  machines?: string[];
  notes: string[];
}

const SMELTING_TYPES: Record<string, string> = {
  "minecraft:smelting": "furnace",
  "minecraft:blasting": "blast_furnace",
  "minecraft:smoking": "smoker",
  "minecraft:campfire_cooking": "campfire",
  "minecraft:stonecutting": "stonecutter",
  "minecraft:smithing": "smithing_table",
};

export async function planCraft(src: PlannerSources, req: PlanRequest): Promise<Plan> {
  const pool = new Map<string, number>();
  for (const s of await src.inventory()) pool.set(s.id, (pool.get(s.id) ?? 0) + s.count);

  const recipeCache = new Map<string, RecipeView[]>();
  const getRecipes = async (item: string) => {
    let r = recipeCache.get(item);
    if (!r) {
      // A recipe needs some input: items, or fluids alone (a refinery).
      const fluidIn = (x: RecipeView) => (x.other_inputs ?? []).some((o) => typeof (o as { fluid?: unknown }).fluid === "string");
      r = (await src.recipesFor(item)).filter((x) => x.result && x.result.id === item && (x.ingredients.length > 0 || fluidIn(x)));
      recipeCache.set(item, r);
    }
    return r;
  };
  const tagCache = new Map<string, string[]>();
  const resolveOptions = async (ing: RecipeIngredient) => {
    if (ing.items.length > 0 || !ing.tag) return ing.items;
    let t = tagCache.get(ing.tag);
    if (!t) {
      t = await src.tagItems(ing.tag);
      tagCache.set(ing.tag, t);
    }
    return t;
  };

  const blockCache = new Map<string, boolean>();
  const isBlock = async (item: string) => {
    if (!src.isBlock) return false;
    let b = blockCache.get(item);
    if (b === undefined) {
      b = await src.isBlock(item).catch(() => false);
      blockCache.set(item, b);
    }
    return b;
  };

  const notes = new Set<string>();
  /** Ids the plan handles as fluids (amounts in mB). */
  const fluids = new Set<string>(src.fluids ?? []);
  // Preferred types first; within a type, the item's own mod's recipe (vanilla planks from oak logs, not Vinery's from
  // apple logs), then the fewest ingredients.
  const rank = (r: RecipeView, item: string) => {
    const idx = req.preferTypes.indexOf(r.type);
    const own = r.id.split(":")[0] === item.split(":")[0] ? 0 : 100;
    // A recipe the grid overrides with another one (shadowed_by) makes something else: last resort only.
    const shadowed = r.shadowed_by ? 500 : 0;
    // Unpacking a storage block (1 -> 9) or packing nine nuggets is a conversion, not a source: below smelting the ore,
    // which deep in a tree (one recipe tried) is the route that ends somewhere real.
    const conversion = isPacking(r) ? 1500 : 0;
    return (idx === -1 ? req.preferTypes.length : idx) * 1000 + own + shadowed + conversion + r.ingredients.length;
  };

  /** Every input of the recipe is held (in the pool or surplus): items, and fluids (any alternative). */
  const heldIn = (r: RecipeView, st: State, withSurplus: boolean) => {
    const has = (x: string) => (st.pool.get(x) ?? 0) + (withSurplus ? (st.surplus.get(x) ?? 0) : 0) > 0;
    const fluidIns = (r.other_inputs ?? [])
      .map((o) => o as { fluid?: unknown; alternatives?: unknown })
      .filter((o) => typeof o.fluid === "string");
    if (r.ingredients.length === 0 && fluidIns.length === 0) return false;
    return (
      r.ingredients.every((i) => i.items.length === 0 || i.items.some(has)) &&
      fluidIns.every((o) => [o.fluid as string, ...(Array.isArray(o.alternatives) ? (o.alternatives as string[]) : [])].some(has))
    );
  };
  const atHand = (r: RecipeView, st: State) => heldIn(r, st, true);

  /** Pick an ingredient option: held > craftable from what we hold > craftable at all > first listed. */
  const chooseOption = async (options: string[], st: State, already: Map<string, number>, recipeNs?: string) => {
    // Among equals, vanilla items first: a tag's first member is often an obscure modded variant (apple logs). Then the
    // recipe's own mod's member (IE's silver ingot for IE's silver plate, not NuclearCraft's).
    const own = (o: string) => recipeNs !== undefined && o.split(":")[0] === recipeNs;
    const ordered = [
      ...options.filter((o) => o.startsWith("minecraft:")),
      ...options.filter((o) => !o.startsWith("minecraft:") && own(o)),
      ...options.filter((o) => !o.startsWith("minecraft:") && !own(o)),
    ];
    let best = ordered[0]!;
    let bestScore = Infinity;
    for (const o of ordered.slice(0, 8)) {
      let score: number;
      if ((st.pool.get(o) ?? 0) + (st.surplus.get(o) ?? 0) > 0 || already.has(o)) score = 0;
      else {
        const rs = await getRecipes(o);
        if (rs.length === 0) score = 3;
        else {
          const fromHeld = rs.some((r) => heldIn(r, st, false));
          score = fromHeld ? 1 : 2;
        }
      }
      if (score < bestScore) {
        bestScore = score;
        best = o;
        if (score === 0) break;
      }
    }
    return best;
  };

  async function need(st: State, item: string, count: number, depth: number, visiting: Set<string>): Promise<void> {
    if (count <= 0) return;
    let rest = count - take(st.surplus, item, count);
    const inv = take(st.pool, item, rest);
    if (inv > 0) st.fromInv.set(item, (st.fromInv.get(item) ?? 0) + inv);
    rest -= inv;
    if (rest <= 0) return;

    let weight = 1;
    const addMissing = (reason: Missing["reason"], into: State = st) => {
      const m = into.missing.get(item);
      const w = m?.weight ?? (reason === "gather" && weight > 1 ? weight : undefined);
      into.missing.set(item, {
        count: (m?.count ?? 0) + rest,
        reason: m?.reason ?? reason,
        ...(w ? { weight: w } : {}),
        ...(fluids.has(item) ? { fluid: true } : {}),
      });
    };
    const all = await getRecipes(item);
    if (all.some((r) => r.result?.fluid && r.result.id === item)) fluids.add(item);
    // A block (a log, sand) can be mined or found: when its recipes only run into loops or depth, gather it. Not a
    // storage block of what we are making (a cast iron block while making cast iron ingots): nobody finds those.
    // A storage block is crafted from what we make and crafted back into it; clay, made from clay balls, only turns back
    // into them in a modded machine, and is dug up.
    let storage = false;
    if (all.some((r) => r.type === "minecraft:crafting" && r.ingredients.length > 0 && r.ingredients.every((i) => i.items.some((o) => visiting.has(o))))) {
      for (const v of visiting) {
        if ((await getRecipes(v)).some((r) => r.type === "minecraft:crafting" && r.ingredients.some((i) => i.items.includes(item)))) {
          storage = true;
          break;
        }
      }
    }
    // A vanilla item that only modded machines make (clay balls from Botania) is what vanilla players gather: a block
    // drop, a mob drop.
    const vanillaDrop = item.startsWith("minecraft:") && all.length > 0 && all.every((r) => !r.type.startsWith("minecraft:"));
    // A block its own mod crafts (Heavy Engineering, sheet metal, Quark's raw copper bricks, planks) is made, not found:
    // never offer to gather it, even when its route runs into a loop further down; the plan then names that.
    const ns = item.split(":")[0];
    const manufactured = all.some(
      (r) =>
        r.type === "minecraft:crafting" &&
        r.id.split(":")[0] === ns &&
        r.ingredients.length > 0 &&
        !r.ingredients.some((i) => i.items.includes(item)),
    );
    const block = depth > 0 && !storage && !manufactured && (vanillaDrop || (await isBlock(item)));
    // Mining a block of nickel to get nickel is mining nine ingots' worth: weigh it as what it holds.
    if (block && !vanillaDrop && src.isStorageBlock && (await src.isStorageBlock(item).catch(() => false))) {
      const sizes = all
        .filter((r) => r.type === "minecraft:crafting" && r.ingredients.length > 1)
        .filter((r) => r.ingredients.every((i) => i.items[0] === r.ingredients[0]!.items[0]))
        .map((r) => r.ingredients.length);
      weight = sizes.length > 0 ? Math.max(...sizes) : 9;
    }
    if (depth >= req.maxDepth) return addMissing(block ? "gather" : "depth_limit");
    // Drop recipes that need something we're already in the middle of making (block <-> ingot loops).
    const candidates = all
      .filter((r) => !r.ingredients.some((i) => i.items.length > 0 && i.items.every((o) => visiting.has(o) || o === item)))
      // Within a type, a recipe whose every ingredient is at hand comes first: deep in a tree only the top recipe is
      // tried, and "fewest ingredients" picked sticks from witch hazel branches over the planks in the inventory.
      .sort((a, b) => rank(a, item) + (atHand(a, st) ? 0 : 50) - (rank(b, item) + (atHand(b, st) ? 0 : 50)));
    // No recipe at all: an ore or other block is mined, and raw_* items are what ores drop, so say "gather".
    // Vanilla items without any recipe (string, bones, clay balls) drop from blocks or mobs: "gather" as well.
    // A filled container with no recipe of its own (a bucket of creosote) is filled: the fluid plus the empty container.
    if (candidates.length === 0 && src.containedFluid) {
      const c = await src.containedFluid(item).catch(() => null);
      if (c && c.amount > 0) {
        fluids.add(c.fluid);
        const nextVisiting = new Set(visiting).add(item);
        await need(st, c.fluid, c.amount * rest, depth + 1, nextVisiting);
        if (c.empty) await need(st, c.empty, rest, depth + 1, nextVisiting);
        st.steps.push({
          item,
          recipe: "fill",
          type: "fill",
          station: "fill",
          crafts: rest,
          produces: rest,
          inputs: [
            { item: c.fluid, count: c.amount * rest, fluid: true },
            ...(c.empty ? [{ item: c.empty, count: rest }] : []),
          ],
        });
        notes.add("A `fill` step fills empty containers with a fluid: a machine's container slots (the coke oven's), or " +
          "action_use_block with the empty container on a tank that holds it.");
        return;
      }
    }
    // Raw ore drops are mined: their recipes only pack or unpack them (raw silver <-> its block) or process ore in a
    // machine (a SAG mill, a laser drill).
    if (RAW_DROP.test(item) && candidates.length > 0 && candidates.every((r) => isPacking(r) || !r.type.startsWith("minecraft:")))
      return addMissing("gather");
    if (candidates.length === 0)
      return addMissing(all.length > 0 ? "cycle" : block || RAW_DROP.test(item) || item.startsWith("minecraft:") ? "gather" : "no_recipe");

    // Near the root, try the top few recipes and keep the cheapest; more of them closest to the root. Packs add
    // one-ingredient conversions from other mods' items that rank first but lead nowhere (cast iron from Nautec's cast
    // iron, iron ingots from essences), while the real route is further down (a campfire recipe; 9 nuggets).
    const tries = depth < TRIAL_DEPTH ? candidates.slice(0, TRIALS_AT[depth] ?? MAX_TRIALS) : candidates.slice(0, 1);
    let best: State | undefined;
    let bestRecipe: RecipeView | undefined;
    let bestCost = Infinity;
    const base = missingCost(st);
    const baseCount = missingCount(st);
    const before = block ? cloneState(st) : undefined;
    for (const recipe of tries) {
      const trial = tries.length === 1 && !block ? st : cloneState(st);
      await apply(trial, recipe, item, rest, depth, visiting);
      const c = cost(trial);
      if (c < bestCost) {
        bestCost = c;
        best = trial;
        bestRecipe = recipe;
      }
      if (missingCost(trial) === base) break; // nothing new to gather: can't do better
    }
    // A block is gathered instead when every recipe leaves something unresolvable (logs from mystical essence), or
    // when the recipe only trades it for as much of something else (Chipped's chains of 1:1 log variants). A real
    // craft that needs more raw material (an iron block from 9 ingots) is kept.
    if (before && best) {
      const gather = before;
      addMissing("gather", gather);
      // Counted in items, not weighted: "as much of something else" is about quantities.
      const recipeNeeds = missingCount(best) - baseCount;
      // ... or when the recipe needs a modded machine and gathering is cheaper overall (bamboo from essence).
      const newMachines = moddedStations(best).length > moddedStations(gather).length;
      // The 1:1 trade is a one-ingredient conversion; a real recipe (an LV coil from wire and a stick) that happens to
      // leave one item to gather is kept.
      const conversion = (bestRecipe?.ingredients.filter((i) => i.items.length > 0).length ?? 0) === 1;
      if (recipeNeeds >= 1000 || (conversion && recipeNeeds === missingCount(gather) - baseCount) || (newMachines && cost(gather) < cost(best)))
        best = gather;
    }
    if (best && best !== st) Object.assign(st, best);
  }

  async function apply(st: State, recipe: RecipeView, item: string, rest: number, depth: number, visiting: Set<string>) {
    const per = Math.max(1, recipe.result!.count);
    const crafts = Math.ceil(rest / per);
    const produced = crafts * per;
    if (produced > rest) st.surplus.set(item, (st.surplus.get(item) ?? 0) + produced - rest);

    const inputs = new Map<string, number>();
    const kept = new Set<string>();
    for (const ing of recipe.ingredients) {
      const all = await resolveOptions(ing);
      if (all.length === 0) continue;
      // Never the item itself or one we are already making: Chipped's "log from chipped log" lists the log itself.
      const usable = all.filter((o) => o !== item && !visiting.has(o));
      const options = usable.length > 0 ? usable : all;
      const choice = await chooseOption(options, st, inputs, recipe.id.split(":")[0]);
      if (ing.kept) {
        if (!inputs.has(choice)) inputs.set(choice, 1);
        kept.add(choice);
        continue;
      }
      inputs.set(choice, (inputs.get(choice) ?? 0) + (ing.count ?? 1) * crafts);
    }

    // Fluids the machine takes (IE's bottling machine: 250 mB of phenolic resin) are planned like items, in mB.
    const otherNeeds: unknown[] = [];
    for (const o of recipe.other_inputs ?? []) {
      const f = o as { fluid?: unknown; amount?: unknown; alternatives?: unknown };
      if (typeof f.fluid === "string") {
        // Alternatives (a fluid tag, a compound ingredient: three mods' ethanol): one held or makeable first.
        const alts = Array.isArray(f.alternatives) ? f.alternatives.filter((x): x is string => typeof x === "string") : [];
        const options = [...new Set([f.fluid, ...alts])];
        const choice = options.length > 1 ? await chooseOption(options, st, inputs, recipe.id.split(":")[0]) : f.fluid;
        fluids.add(choice);
        const amount = typeof f.amount === "number" && f.amount > 0 ? f.amount : 1000;
        inputs.set(choice, (inputs.get(choice) ?? 0) + amount * crafts);
      } else otherNeeds.push(o);
    }

    const nextVisiting = new Set(visiting).add(item);
    for (const [inItem, inCount] of inputs) await need(st, inItem, inCount, depth + 1, nextVisiting);
    // Tools the grid gives back are there again for later steps.
    for (const k of kept) st.surplus.set(k, (st.surplus.get(k) ?? 0) + 1);

    let station = SMELTING_TYPES[recipe.type] ?? recipe.type;
    if (recipe.type === "minecraft:crafting") {
      const big = recipe.grid ? recipe.grid.w > 2 || recipe.grid.h > 2 : recipe.ingredients.length > 4;
      station = big ? "crafting_table" : "inventory";
    }
    st.steps.push({
      item,
      recipe: recipe.id,
      type: recipe.type,
      station,
      crafts,
      produces: produced,
      inputs: [...inputs.entries()].map(([i, c]) => ({ item: i, count: c, ...(fluids.has(i) ? { fluid: true } : {}) })),
      ...(otherNeeds.length ? { also_needs: otherNeeds } : {}),
      ...(recipe.result?.fluid ? { fluid: true } : {}),
    });
  }

  const root: State = { pool, surplus: new Map(), steps: [], missing: new Map(), fromInv: new Map(), owned: new Set(pool.keys()) };
  await need(root, req.item, req.count, 0, new Set());

  if (fluids.size > 0 || root.steps.some((s) => s.fluid))
    notes.add("Fluid amounts are in mB (1000 = one bucket). Move fluids with a bucket or tank (action_use_block on the " +
      "machine; fluid_change says what moved) or with pipes.");
  for (const s of root.steps) {
    if (["furnace", "blast_furnace", "smoker", "campfire"].includes(s.station))
      notes.add("Smelting/cooking steps also need fuel (not counted).");
    if (!s.type.startsWith("minecraft:"))
      notes.add("Steps with a modded `station` run in that mod's machine; check the recipe's `data` for energy/fluids.");
  }
  if ([...root.missing.values()].some((m) => m.reason === "cycle"))
    notes.add("Some items only have recipes that loop back (e.g. ingot<->block); obtain them another way.");

  const machines = moddedStations(root);
  if (machines.length > 0)
    notes.add(
      `The plan needs ${machines.length} modded machine(s). If an intermediate is a common drop or loot (flint from ` +
        "gravel, string from cobwebs), gathering it is often far easier: check knowledge_search and item_info.",
    );

  const alternatives = (await getRecipes(req.item)).map((r) => ({ recipe: r.id, type: r.type }));
  const chosen = root.steps.at(-1)?.recipe;
  return {
    target: { item: req.item, count: req.count },
    complete: root.missing.size === 0,
    steps: mergeSteps(root.steps),
    missing: [...root.missing.entries()].map(([item, v]) => ({ item, ...v })),
    from_inventory: [...root.fromInv.entries()].map(([item, count]) => ({ item, count })),
    alternatives: alternatives.filter((a) => a.recipe !== chosen),
    ...(machines.length > 0 ? { machines } : {}),
    notes: [...notes],
  };
}

/** Unpacking a storage block (1 -> 9) or packing nine of one item: a conversion, not a source. */
function isPacking(r: RecipeView): boolean {
  if (r.type !== "minecraft:crafting") return false;
  const first = r.ingredients[0]?.items[0];
  const unpack = r.ingredients.length === 1 && (r.result?.count ?? 1) >= 9;
  const pack = r.ingredients.length === 9 && r.ingredients.every((i) => i.items[0] === first);
  return unpack || pack;
}

const TRIAL_DEPTH = 4;
const MAX_TRIALS = 3;
const TRIALS_AT = [8, 6];

interface Missing {
  count: number;
  reason: "no_recipe" | "gather" | "cycle" | "depth_limit";
  /** Cost of gathering one, in raw items: 9 for a block of nickel (it holds nine ingots), 1 otherwise. */
  weight?: number;
  /** A fluid: count is in mB, and a bucket (1000 mB) costs like one item. */
  fluid?: boolean;
}

interface State {
  pool: Map<string, number>;
  /** Surplus produced by earlier crafts (e.g. 4 planks from one log when only 2 were needed). */
  surplus: Map<string, number>;
  steps: PlanStep[];
  missing: Map<string, Missing>;
  fromInv: Map<string, number>;
  /** Items the player had at the start: proven obtainable, so missing more of them weighs less. Shared, never changed. */
  owned: Set<string>;
}

function cloneState(s: State): State {
  return {
    pool: new Map(s.pool),
    surplus: new Map(s.surplus),
    steps: s.steps.map((x) => ({ ...x, inputs: x.inputs.map((i) => ({ ...i })) })),
    missing: new Map([...s.missing].map(([k, v]) => [k, { ...v }])),
    fromInv: new Map(s.fromInv),
    owned: s.owned,
  };
}

const VANILLA_STATIONS = new Set(["fill", "inventory", "crafting_table", "furnace", "blast_furnace", "smoker", "campfire", "stonecutter", "smithing_table"]);

/** Ore drops (raw_iron, mekanism:raw_osmium): obtained by mining, though not blocks themselves. */
const RAW_DROP = /:raw_[a-z0-9_]+$/;

function moddedStations(s: State): string[] {
  return [...new Set(s.steps.map((x) => x.station).filter((x) => !VANILLA_STATIONS.has(x)))];
}

/**
 * Items still to gather; unresolvable ones (cycles, depth) weigh far more than plain raw materials, and each modded
 * machine needed counts like gathering 20 items (it has to be built first).
 */
function cost(s: State): number {
  return missingCost(s) + moddedStations(s).length * 20 + s.steps.length * 0.01;
}

/** Items left to obtain, unweighted (loops and depth limits still count 1000 each). */
function missingCount(s: State): number {
  let c = 0;
  for (const m of s.missing.values())
    c += m.fluid ? m.count / 1000 : m.reason === "cycle" || m.reason === "depth_limit" ? m.count * 1000 : m.count;
  return c;
}

/**
 * What is left to obtain, weighted. An item the player already holds is clearly obtainable (0.1 each: six more iron
 * chunks beat one iron ore the pack may not have); a block can be mined (1); an item with no recipe that the player
 * has never had may have no source at all in this pack (10), so a chain through held iron chunks beats a one-step
 * conversion from another mod's ingot. Loops and depth limits mean the plan is unfinished (1000).
 */
function missingCost(s: State): number {
  let c = 0;
  for (const [item, m] of s.missing) {
    if (m.fluid) c += (m.count / 1000) * (m.reason === "gather" ? 1 : 10);
    else if (m.reason === "cycle" || m.reason === "depth_limit") c += m.count * 1000;
    else if (s.owned.has(item)) c += m.count * 0.1;
    else c += m.reason === "gather" ? m.count * (m.weight ?? 1) : m.count * 10;
  }
  return c;
}

function take(map: Map<string, number>, item: string, want: number): number {
  const have = map.get(item) ?? 0;
  const used = Math.min(have, want);
  if (used > 0) map.set(item, have - used);
  return used;
}

/** Merge repeated steps for the same recipe (an item needed by several branches), keeping first position. */
function mergeSteps(steps: PlanStep[]): PlanStep[] {
  const out: PlanStep[] = [];
  const byRecipe = new Map<string, PlanStep>();
  for (const s of steps) {
    // Fill steps share the recipe "fill": merge them per item.
    const key = s.recipe === "fill" ? `fill ${s.item}` : s.recipe;
    const prev = byRecipe.get(key);
    if (!prev) {
      const copy = { ...s, inputs: s.inputs.map((i) => ({ ...i })) };
      byRecipe.set(key, copy);
      out.push(copy);
      continue;
    }
    prev.crafts += s.crafts;
    prev.produces += s.produces;
    for (const i of s.inputs) {
      const p = prev.inputs.find((x) => x.item === i.item);
      if (p) p.count += i.count;
      else prev.inputs.push({ ...i });
    }
  }
  return out;
}

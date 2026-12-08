package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;

/**
 * Recipe lookups over every recipe type, vanilla and modded. Each recipe includes its own serializer JSON
 * ("data"), so machine-specific fields (energy, time, fluids, chemicals, mana ...) are visible without per-mod code.
 */
public final class RecipeApi {
    private RecipeApi() {}

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("recipes.for")
                .desc("Recipes that produce an item (any recipe type: crafting, smelting, modded machines; vanilla "
                        + "types listed first). Machine recipes list their item inputs as ingredients with counts and "
                        + "chemicals/fluids as other_inputs; kept: true marks a tool the grid gives back; "
                        + "shadowed_by names another recipe the grid picks for the same ingredients (crafting it gives that "
                        + "item instead). For a full crafting tree use craft_plan instead.")
                .params(Schema.object()
                        .req("item", Schema.str(), "Item id, or a fluid id (e.g. immersiveengineering:phenolic_resin) for recipes that make a fluid")
                        .opt("type", Schema.str(), "Only this recipe type, e.g. 'minecraft:crafting' or 'mekanism:enriching'")
                        .opt("detail", Schema.bool(true), "Include each recipe's raw data (machine-specific fields)")
                        .opt("limit", Schema.integer(1, 50, 10), "Max recipes"))
                .handler(c -> query(c, true)));

        r.register(RpcMethod.<Ctx>builder("recipes.uses")
                .desc("Recipes that consume an item, i.e. what you can make from it.")
                .params(Schema.object()
                        .req("item", Schema.str(), "Item id, or a fluid id for recipes that take a fluid")
                        .opt("type", Schema.str(), "Only this recipe type")
                        .opt("detail", Schema.bool(false), "Include raw recipe data")
                        .opt("limit", Schema.integer(1, 100, 20), "Max recipes"))
                .handler(c -> query(c, false)));

        r.register(RpcMethod.<Ctx>builder("recipes.get")
                .desc("One recipe by id with its full data.")
                .params(Schema.object().req("id", Schema.str(), "Recipe id"))
                .handler(RecipeApi::get));

        r.register(RpcMethod.<Ctx>builder("recipes.types")
                .desc("All recipe types with recipe counts. Modded machine types reveal which machines exist.")
                .handler(RecipeApi::types));
    }

    private static CompletableFuture<RecipeIndex> index(Ctx c) {
        return RecipeIndex.get(c.level().getRecipeManager(), c.registries());
    }

    static Object query(Ctx c, boolean producing) {
        String raw = c.p().str("item");
        var asFluid = net.minecraft.resources.ResourceLocation.tryParse(raw.contains(":") ? raw : "minecraft:" + raw);
        boolean fluidQuery = asFluid != null && RecipeIndex.isFluid(asFluid);
        String item = fluidQuery
                ? asFluid.toString()
                : BuiltInRegistries.ITEM.getKey(Lookup.item(raw)).toString();
        String type = c.p().optStr("type");
        boolean detail = c.p().bool("detail", producing);
        int limit = c.p().integer("limit", producing ? 10 : 20, 1, 100);
        HolderLookup.Provider regs = c.registries();
        Thread caller = Thread.currentThread();
        net.minecraft.world.level.Level level = c.level();
        return index(c).thenApply(idx -> {
            // The shadow check matches recipes against the level, so only on the handler's (main) thread: when the
            // index was still being built, this runs on the builder's thread and skips it.
            boolean onMain = Thread.currentThread() == caller;
            List<RecipeIndex.Entry> found = new java.util.ArrayList<>(producing ? idx.producing(item) : idx.using(item));
            // Vanilla types first (crafting, smelting): a pack can list a dozen machine routes (particle accelerators,
            // alloy smelters) before the plain furnace recipe, and a limit would cut that off.
            found.sort(java.util.Comparator.comparingInt(e -> e.type().startsWith("minecraft:") ? 0 : 1));
            JsonArray arr = new JsonArray();
            int total = 0;
            for (RecipeIndex.Entry e : found) {
                if (type != null && !e.type().equals(type)) continue;
                total++;
                if (arr.size() < limit) {
                    JsonObject j = RecipeIndex.toJson(e, regs, detail);
                    if (fluidQuery && producing && e.json() != null) {
                        // Asked for a fluid: the result is that fluid (the coke oven's creosote, not its coal coke).
                        String ns = e.type().contains(":") ? e.type().substring(0, e.type().indexOf(':')) : "minecraft";
                        JsonElement main = j.get("result");
                        if (main instanceof JsonObject m && !item.equals(m.get("id").getAsString())) {
                            j.add("result", dev.allay.bridge.Json.obj("id", item, "count",
                                    Math.max(1, RecipeIndex.fluidAmount(e.json(), item, ns)), "fluid", true));
                            j.add("also_makes", m);
                        }
                    }
                    if (onMain && producing) {
                        JsonObject sh = shadowedBy(e.holder(), level);
                        if (sh != null) j.add("shadowed_by", sh);
                    }
                    arr.add(j);
                }
            }
            JsonObject o = new JsonObject();
            o.addProperty("item", item);
            o.add("recipes", arr);
            o.addProperty("total", total);
            if (total == 0 && producing) {
                o.addProperty("hint", "No recipe produces this item: it is probably gathered (mined, dropped, "
                        + "generated by a machine/worldgen). Check item_info and knowledge_search.");
            }
            return o;
        });
    }

    /**
     * For a crafting recipe: the other recipe the game picks when the grid holds this one's ingredients (each
     * ingredient's first item), if that makes a different item. Quark's chest-from-any-logs recipe loses to its
     * oak-chest recipe once the logs are oak, so crafting it gives oak chests.
     */
    static @org.jetbrains.annotations.Nullable JsonObject shadowedBy(net.minecraft.world.item.crafting.RecipeHolder<?> h,
            net.minecraft.world.level.Level level) {
        if (!(h.value() instanceof net.minecraft.world.item.crafting.CraftingRecipe cr) || cr.isSpecial()) return null;
        try {
            var ings = cr.getIngredients();
            int w, hgt;
            if (cr instanceof net.minecraft.world.item.crafting.ShapedRecipe sr) {
                w = sr.getWidth();
                hgt = sr.getHeight();
            } else {
                w = Math.min(3, Math.max(1, ings.size()));
                hgt = (ings.size() + w - 1) / w;
            }
            if (w * hgt < ings.size() || w > 3 || hgt > 3) return null;
            List<net.minecraft.world.item.ItemStack> items = new java.util.ArrayList<>();
            for (int i = 0; i < w * hgt; i++) {
                net.minecraft.world.item.ItemStack st = net.minecraft.world.item.ItemStack.EMPTY;
                if (i < ings.size() && !ings.get(i).isEmpty()) {
                    var options = ings.get(i).getItems();
                    if (options.length == 0) return null;
                    st = options[0].copyWithCount(1);
                }
                items.add(st);
            }
            var input = net.minecraft.world.item.crafting.CraftingInput.of(w, hgt, items);
            // A recipe that does not match a grid of its own ingredients' first items (Quark's mixed-wood chests want
            // more than one kind of log) makes whatever does match. Otherwise the first match wins, except with
            // Polymorph, where the player's choice wins and menu_craft makes that choice.
            boolean matches = cr.matches(input, level);
            if (matches && dev.allay.integration.polymorph.Polymorph.loaded()) return null;
            var won = level.getRecipeManager().getRecipeFor(net.minecraft.world.item.crafting.RecipeType.CRAFTING, input, level);
            if (won.isEmpty() || won.get().id().equals(h.id())) return null;
            var mine = cr.getResultItem(level.registryAccess());
            var theirs = won.get().value().assemble(input, level.registryAccess());
            if (net.minecraft.world.item.ItemStack.isSameItem(mine, theirs)) return null;
            JsonObject o = dev.allay.bridge.Json.obj("recipe", won.get().id().toString(), "makes", Ser.id(theirs),
                    "with", Ser.id(items.stream().filter(x -> !x.isEmpty()).findFirst().orElse(net.minecraft.world.item.ItemStack.EMPTY)));
            if (!matches) o.addProperty("note", "this recipe does not match one kind of each ingredient (it may want them mixed)");
            return o;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static Object get(Ctx c) {
        var id = Lookup.rl(c.p().str("id"));
        HolderLookup.Provider regs = c.registries();
        return index(c).thenApply(idx -> {
            RecipeIndex.Entry e = idx.byId(id);
            if (e == null) throw RpcException.invalidParams("unknown recipe " + id);
            return RecipeIndex.toJson(e, regs, true);
        });
    }

    static Object types(Ctx c) {
        return index(c).thenApply(idx -> {
            JsonObject o = new JsonObject();
            o.add("types", WorldApi.sortedCounts(idx.typeCounts(), 1000));
            o.addProperty("total_recipes", idx.size());
            return o;
        });
    }
}

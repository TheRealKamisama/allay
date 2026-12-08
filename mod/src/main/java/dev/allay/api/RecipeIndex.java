package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.ShapedRecipe;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Item → recipes index over every loaded recipe, including modded types. Outputs come from
 * {@link Recipe#getResultItem} and, for recipes that don't use it (multi-output machines), from the recipe's own
 * codec JSON under keys like "result"/"output". That makes it work for mods we've never heard of.
 */
public final class RecipeIndex {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/recipes");
    private static final Pattern OUTPUT_KEY = Pattern.compile("(?i).*(result|output|product).*");

    public record Entry(RecipeHolder<?> holder, String type, Set<String> outputs, Set<String> inputs,
            @Nullable JsonElement json) {}

    private final Map<String, List<Entry>> byOutput = new HashMap<>();
    private final Map<String, List<Entry>> byInput = new HashMap<>();
    private final Map<ResourceLocation, Entry> byId = new HashMap<>();
    private final Map<String, Integer> typeCounts = new HashMap<>();

    private static @Nullable RecipeManager cachedFor;
    private static int cachedSize;
    private static @Nullable CompletableFuture<RecipeIndex> cached;

    /** Returns the (possibly still building) index for this manager. Build runs off-thread. */
    public static synchronized CompletableFuture<RecipeIndex> get(RecipeManager rm, HolderLookup.Provider regs) {
        int size = rm.getRecipes().size();
        if (cached != null && cachedFor == rm && cachedSize == size && !cached.isCompletedExceptionally()) return cached;
        cachedFor = rm;
        cachedSize = size;
        List<RecipeHolder<?>> snapshot = new ArrayList<>(rm.getRecipes());
        cached = CompletableFuture.supplyAsync(() -> build(snapshot, regs));
        return cached;
    }

    public static synchronized void invalidate() {
        cached = null;
        cachedFor = null;
    }

    private static RecipeIndex build(List<RecipeHolder<?>> recipes, HolderLookup.Provider regs) {
        long t0 = System.nanoTime();
        RecipeIndex idx = new RecipeIndex();
        var ops = regs.createSerializationContext(JsonOps.INSTANCE);
        for (RecipeHolder<?> h : recipes) {
            Recipe<?> r = h.value();
            String type = String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType()));
            Set<String> outs = new LinkedHashSet<>();
            Set<String> ins = new LinkedHashSet<>();
            try {
                ItemStack res = r.getResultItem(regs);
                if (!res.isEmpty()) outs.add(Ser.id(res));
            } catch (RuntimeException ignored) {
                // some recipes need a real input to compute a result
            }
            try {
                for (Ingredient ing : r.getIngredients()) {
                    for (ItemStack s : ing.getItems()) ins.add(Ser.id(s));
                }
            } catch (RuntimeException ignored) {
                // custom ingredients may fail outside a world
            }
            JsonElement json = null;
            try {
                json = Recipe.CODEC.encodeStart(ops, r).result().orElse(null);
            } catch (RuntimeException ignored) {
                // a few mods have non-encodable recipes
            }
            if (json != null) collectIds(json, false, outs, ins);
            Entry e = new Entry(h, type, outs, ins, json);
            idx.byId.put(h.id(), e);
            idx.typeCounts.merge(type, 1, Integer::sum);
            for (String o : outs) idx.byOutput.computeIfAbsent(o, k -> new ArrayList<>()).add(e);
            for (String i : ins) idx.byInput.computeIfAbsent(i, k -> new ArrayList<>()).add(e);
        }
        LOG.info("Indexed {} recipes ({} types) in {} ms", recipes.size(), idx.typeCounts.size(), (System.nanoTime() - t0) / 1_000_000);
        return idx;
    }

    /** A registered fluid that is not also an item id, and not empty. */
    static boolean isFluid(ResourceLocation rl) {
        return BuiltInRegistries.FLUID.containsKey(rl) && !BuiltInRegistries.ITEM.containsKey(rl) && !rl.getPath().equals("empty");
    }

    /** Walks recipe JSON; item and fluid ids under output-like keys are outputs, others are inputs. */
    private static void collectIds(JsonElement el, boolean underOutput, Set<String> outs, Set<String> ins) {
        if (el.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
                boolean out = underOutput || OUTPUT_KEY.matcher(e.getKey()).matches();
                JsonElement v = e.getValue();
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()
                        && (e.getKey().equals("id") || e.getKey().equals("item") || e.getKey().equals("fluid")
                                || OUTPUT_KEY.matcher(e.getKey()).matches())) {
                    String s = v.getAsString();
                    ResourceLocation rl = ResourceLocation.tryParse(s);
                    if (rl != null && BuiltInRegistries.ITEM.containsKey(rl) && !s.equals("minecraft:air")) {
                        (out ? outs : ins).add(rl.toString());
                    } else if (rl != null && isFluid(rl)) {
                        // A fluid ({"fluid": ..., "amount": n} or a FluidStack's {"id": ...}): indexed by its id too, so
                        // recipes.for finds what makes phenolic resin and recipes.uses what takes water.
                        (out ? outs : ins).add(rl.toString());
                    }
                } else if (!out && e.getKey().equals("tag") && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
                    // Modded recipes often list inputs as {"tag": ..., "count": n} in their own fields (FTB Stuff's jar):
                    // index every item of the tag, so recipes.uses finds them.
                    ResourceLocation rl = ResourceLocation.tryParse(v.getAsString().replaceFirst("^#", ""));
                    if (rl != null) {
                        var tag = BuiltInRegistries.ITEM.getTag(net.minecraft.tags.TagKey.create(net.minecraft.core.registries.Registries.ITEM, rl));
                        if (tag.isPresent()) {
                            int n = 0;
                            for (var holder : tag.get()) {
                                if (n++ >= 64) break;
                                ins.add(BuiltInRegistries.ITEM.getKey(holder.value()).toString());
                            }
                        }
                    }
                } else {
                    collectIds(v, out, outs, ins);
                }
            }
        } else if (el.isJsonArray()) {
            for (JsonElement x : el.getAsJsonArray()) collectIds(x, underOutput, outs, ins);
        }
    }

    public List<Entry> producing(String itemId) {
        return byOutput.getOrDefault(itemId, List.of());
    }

    public List<Entry> using(String itemId) {
        return byInput.getOrDefault(itemId, List.of());
    }

    public @Nullable Entry byId(ResourceLocation id) {
        return byId.get(id);
    }

    public Map<String, Integer> typeCounts() {
        return typeCounts;
    }

    public int size() {
        return byId.size();
    }

    /** Agent-facing JSON for a recipe. */
    public static JsonObject toJson(Entry e, HolderLookup.Provider regs, boolean detail) {
        Recipe<?> r = e.holder().value();
        JsonObject o = new JsonObject();
        o.addProperty("id", e.holder().id().toString());
        o.addProperty("type", e.type());
        ItemStack res = ItemStack.EMPTY;
        try {
            res = r.getResultItem(regs);
        } catch (RuntimeException ignored) {
            // see build()
        }
        if (!res.isEmpty()) {
            o.add("result", dev.allay.bridge.Json.obj("id", Ser.id(res), "count", res.getCount()));
        } else if (!e.outputs().isEmpty()) {
            // An item output before a fluid one: callers match "result" against the item they want.
            String first = e.outputs().stream().filter(RecipeIndex::isItem).findFirst().orElse(e.outputs().iterator().next());
            o.add("result", dev.allay.bridge.Json.obj("id", first, "count", e.json() == null ? 1 : outputCount(e.json(), first, false)));
            if (e.outputs().size() > 1) o.add("outputs", dev.allay.bridge.Json.strings(e.outputs()));
        }
        JsonArray ings = new JsonArray();
        try {
            for (Ingredient ing : r.getIngredients()) {
                if (ing.isEmpty()) continue;
                ings.add(ingredient(ing));
            }
        } catch (RuntimeException ignored) {
            // custom ingredient failure; data still has the details
        }
        JsonArray other = new JsonArray();
        if (e.json() != null && !e.type().startsWith("minecraft:")) {
            // A modded machine recipe with its own input fields: read them as ingredients with counts. Some list only
            // part of their inputs in getIngredients (IE's blueprint recipes leave out the sized ones), so the JSON wins
            // when it names more.
            JsonArray fromJson = machineIngredients(e.json(), other, RecipeIndex::isItem, id -> tagItems(id, 8));
            if (fromJson.size() > ings.size()) ings = fromJson;
            else other = new JsonArray();
        }
        if (e.json() != null && e.type().equals("immersiveengineering:blueprint") && e.json().isJsonObject()
                && e.json().getAsJsonObject().has("category")) {
            // Made on the Engineer's Workbench, with an Engineer's Blueprint of this category in it.
            other.add(dev.allay.bridge.Json.obj("blueprint", e.json().getAsJsonObject().get("category").getAsString(),
                    "note", "an Engineer's Blueprint of this category (immersiveengineering:blueprint) in the Engineer's Workbench"));
        }
        if (!other.isEmpty()) o.add("other_inputs", other);
        o.add("ingredients", ings);
        if (ings.isEmpty() && !e.inputs().isEmpty()) {
            // A modded recipe with its own input fields: name what it takes (amounts are in data, detail=true).
            JsonArray in = new JsonArray();
            int n = 0;
            for (String id : e.inputs()) {
                if (n++ >= 8) break;
                in.add(id);
            }
            o.add("inputs", in);
            if (e.inputs().size() > 8) o.addProperty("more_inputs", e.inputs().size() - 8);
        }
        if (r instanceof ShapedRecipe sr) o.add("grid", dev.allay.bridge.Json.obj("w", sr.getWidth(), "h", sr.getHeight()));
        if (detail && e.json() != null) o.add("data", e.json());
        return o;
    }

    private static boolean isItem(String id) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        return rl != null && !id.equals("minecraft:air") && BuiltInRegistries.ITEM.containsKey(rl);
    }

    /** Up to {@code max + 1} items of an item tag (one more than shown, to tell that there are more); empty if no such tag. */
    private static List<String> tagItems(String tag, int max) {
        ResourceLocation rl = ResourceLocation.tryParse(tag.replaceFirst("^#", ""));
        List<String> out = new ArrayList<>();
        if (rl == null) return out;
        var t = BuiltInRegistries.ITEM.getTag(net.minecraft.tags.TagKey.create(net.minecraft.core.registries.Registries.ITEM, rl));
        if (t.isEmpty()) return out;
        for (var h : t.get()) {
            if (out.size() > max) break;
            out.add(BuiltInRegistries.ITEM.getKey(h.value()).toString());
        }
        return out;
    }

    /**
     * The inputs of a modded machine recipe, read from its own JSON fields ({"item_input": {"tag": ..., "count": 1}},
     * {"input": {"ingredient": {...}, "amount": 2}}, arrays of these), in the shape of {@link #ingredient}: items or a
     * tag with its first items, and a count when above 1. Chemicals, fluids and the like go to {@code other}: they
     * are not items a player carries.
     */
    static JsonArray machineIngredients(JsonElement json, JsonArray other, java.util.function.Predicate<String> isItem,
            java.util.function.Function<String, List<String>> tagItems) {
        JsonArray out = new JsonArray();
        if (!json.isJsonObject()) return out;
        for (Map.Entry<String, JsonElement> e : json.getAsJsonObject().entrySet()) {
            if (e.getKey().equals("type") || OUTPUT_KEY.matcher(e.getKey()).matches()) continue;
            addMachineInput(e.getValue(), 1, out, other, isItem, tagItems, 0);
        }
        return out;
    }

    private static void addMachineInput(JsonElement v, int outerCount, JsonArray out, JsonArray other,
            java.util.function.Predicate<String> isItem, java.util.function.Function<String, List<String>> tagItems, int depth) {
        if (depth > 4) return;
        if (v.isJsonArray()) {
            for (JsonElement x : v.getAsJsonArray()) addMachineInput(x, outerCount, out, other, isItem, tagItems, depth + 1);
            return;
        }
        if (!v.isJsonObject()) return;
        JsonObject o = v.getAsJsonObject();
        int count = Math.max(outerCount, Math.max(intOf(o, "count"), intOf(o, "amount")));
        if (o.has("ingredient") || o.has("basePredicate")) {
            // "basePredicate" + "count": Immersive Engineering's sized ingredient.
            JsonElement inner = o.has("ingredient") ? o.get("ingredient") : o.get("basePredicate");
            if (inner.isJsonArray()) {
                // A list under "ingredient" holds alternatives for one input: merge them.
                JsonArray alts = new JsonArray();
                addMachineInput(inner, count, alts, other, isItem, tagItems, depth + 1);
                if (alts.isEmpty()) return;
                JsonObject ing = new JsonObject();
                JsonArray items = new JsonArray();
                for (JsonElement a : alts) for (JsonElement i : a.getAsJsonObject().getAsJsonArray("items")) if (items.size() < 8) items.add(i);
                ing.add("items", items);
                if (count > 1) ing.addProperty("count", count);
                out.add(ing);
            } else {
                addMachineInput(inner, count, out, other, isItem, tagItems, depth + 1);
            }
            return;
        }
        String item = strOf(o, "item") != null ? strOf(o, "item") : strOf(o, "id");
        if (item != null && isItem.test(item)) {
            JsonObject ing = new JsonObject();
            JsonArray items = new JsonArray();
            items.add(item);
            ing.add("items", items);
            if (count > 1) ing.addProperty("count", count);
            out.add(ing);
            return;
        }
        String tag = strOf(o, "tag");
        if (tag != null) {
            List<String> members = tagItems.apply(tag);
            if (!members.isEmpty()) {
                JsonObject ing = new JsonObject();
                ing.addProperty("tag", tag.replaceFirst("^#", ""));
                JsonArray items = new JsonArray();
                for (int i = 0; i < Math.min(8, members.size()); i++) items.add(members.get(i));
                ing.add("items", items);
                if (members.size() > 8) ing.addProperty("more", true);
                if (count > 1) ing.addProperty("count", count);
                out.add(ing);
                return;
            }
        }
        for (String k : new String[] {"chemical", "gas", "infuse_type", "fluid", "tag", "id"}) {
            String name = strOf(o, k);
            if (name != null) {
                JsonObject x = new JsonObject();
                x.addProperty(k.equals("id") || k.equals("tag") ? "fluid_or_other" : k, name);
                if (count > 1) x.addProperty("amount", count);
                other.add(x);
                return;
            }
        }
    }

    private static int intOf(JsonObject o, String k) {
        try {
            return o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isNumber() ? o.get(k).getAsInt() : 0;
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static @Nullable String strOf(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isString() ? o.get(k).getAsString() : null;
    }

    /** The count next to {@code id} under an output-like key in modded recipe JSON ({"results": [{"id": ..., "count": 9}]}); 1 if none. */
    static int outputCount(JsonElement el, String id, boolean underOutput) {
        if (el.isJsonArray()) {
            for (JsonElement x : el.getAsJsonArray()) {
                int n = outputCount(x, id, underOutput);
                if (n > 1) return n;
            }
        } else if (el.isJsonObject()) {
            JsonObject o = el.getAsJsonObject();
            if (underOutput && o.has("count") && o.get("count").isJsonPrimitive()) {
                for (String k : new String[] {"id", "item"}) {
                    if (o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsString().equals(id)) {
                        try {
                            return Math.max(1, o.get("count").getAsInt());
                        } catch (NumberFormatException ex) {
                            return 1;
                        }
                    }
                }
            }
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                int n = outputCount(e.getValue(), id, underOutput || OUTPUT_KEY.matcher(e.getKey()).matches());
                if (n > 1) return n;
            }
        }
        return 1;
    }

    private static JsonObject ingredient(Ingredient ing) {
        JsonObject o = new JsonObject();
        if (!ing.isCustom()) {
            for (Ingredient.Value v : ing.getValues()) {
                if (v instanceof Ingredient.TagValue tv) {
                    o.addProperty("tag", tv.tag().location().toString());
                    break;
                }
            }
        }
        ItemStack[] items = ing.getItems();
        JsonArray ids = new JsonArray();
        for (int i = 0; i < Math.min(8, items.length); i++) ids.add(Ser.id(items[i]));
        o.add("items", ids);
        if (items.length > 8) o.addProperty("more", items.length - 8);
        // A tool the grid gives back (the Engineer's Hammer, a knife): one is enough for any number of crafts.
        if (items.length > 0 && java.util.Arrays.stream(items).allMatch(RecipeIndex::keptInGrid)) o.addProperty("kept", true);
        return o;
    }

    private static boolean keptInGrid(ItemStack st) {
        try {
            return st.hasCraftingRemainingItem() && ItemStack.isSameItem(st.getCraftingRemainingItem(), st);
        } catch (RuntimeException ex) {
            return false; // a mod's remainder logic that needs a real crafting context
        }
    }
}

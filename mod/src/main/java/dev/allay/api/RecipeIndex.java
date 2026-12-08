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
            if (json == null) json = fromFields(r, ops);
            if (json != null) {
                String ns = type.contains(":") ? type.substring(0, type.indexOf(':')) : "minecraft";
                collectIds(json, false, outs, ins, ns);
                // No output found, but a fluid: what the machine makes (IE's fermenter and squeezer: {"fluid": ...}).
                if (outs.isEmpty() && json.isJsonObject() && json.getAsJsonObject().get("fluid") instanceof JsonObject f) {
                    for (String id : fluidIds(f)) {
                        ins.remove(id);
                        outs.add(id);
                    }
                }
            }
            Entry e = new Entry(h, type, outs, ins, json);
            idx.byId.put(h.id(), e);
            idx.typeCounts.merge(type, 1, Integer::sum);
            for (String o : outs) idx.byOutput.computeIfAbsent(o, k -> new ArrayList<>()).add(e);
            for (String i : ins) idx.byInput.computeIfAbsent(i, k -> new ArrayList<>()).add(e);
        }
        LOG.info("Indexed {} recipes ({} types) in {} ms", recipes.size(), idx.typeCounts.size(), (System.nanoTime() - t0) / 1_000_000);
        return idx;
    }

    /**
     * For a recipe its codec cannot encode (IE's fermenter on the client): its own fields as JSON, by field name, each
     * value encoded with its type's codec (item and fluid stacks, ingredients, a class's own public CODEC, or a no-argument
     * get() that gives an ItemStack). The output/input rules then read it like recipe JSON. Null when nothing encodes.
     */
    static @Nullable JsonObject fromFields(Recipe<?> r, com.mojang.serialization.DynamicOps<JsonElement> ops) {
        JsonObject o = new JsonObject();
        // Base classes often keep the same input or output again in a list (IE's MultiblockRecipe.inputList): skip
        // values already seen, so nothing is counted twice.
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Class<?> c = r.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || o.has(f.getName())) continue;
                try {
                    f.setAccessible(true);
                    JsonElement v = encodeValue(f.get(r), ops, 0);
                    if (v == null || v.isJsonPrimitive()) {
                        if (v != null) o.add(f.getName(), v);
                        continue;
                    }
                    if (v.isJsonArray()) {
                        JsonArray fresh = new JsonArray();
                        for (JsonElement x : v.getAsJsonArray()) if (seen.add(x.toString())) fresh.add(x);
                        if (!fresh.isEmpty()) o.add(f.getName(), fresh);
                    } else if (seen.add(v.toString())) {
                        o.add(f.getName(), v);
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // a field we cannot read
                }
            }
        }
        boolean any = o.entrySet().stream().anyMatch(e -> !e.getValue().isJsonPrimitive());
        if (!any) return null;
        o.addProperty("type", String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType())));
        o.addProperty("allay_note", "rebuilt from the recipe's fields: its codec could not encode it");
        return o;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static @Nullable JsonElement encodeValue(@Nullable Object v, com.mojang.serialization.DynamicOps<JsonElement> ops, int depth) {
        if (v == null || depth > 2) return null;
        if (v instanceof Number n) return new com.google.gson.JsonPrimitive(n);
        if (v instanceof Boolean b) return new com.google.gson.JsonPrimitive(b);
        if (v instanceof java.util.Optional<?> opt) return opt.map(x -> encodeValue(x, ops, depth + 1)).orElse(null);
        if (v instanceof ItemStack st) return st.isEmpty() ? null : ItemStack.CODEC.encodeStart(ops, st).result().orElse(null);
        if (v instanceof net.neoforged.neoforge.fluids.FluidStack fs) {
            return fs.isEmpty() ? null : net.neoforged.neoforge.fluids.FluidStack.CODEC.encodeStart(ops, fs).result().orElse(null);
        }
        if (v instanceof Ingredient ing) return ing.isEmpty() ? null : Ingredient.CODEC.encodeStart(ops, ing).result().orElse(null);
        if (v instanceof net.neoforged.neoforge.fluids.crafting.SizedFluidIngredient sf) {
            return net.neoforged.neoforge.fluids.crafting.SizedFluidIngredient.FLAT_CODEC.encodeStart(ops, sf).result().orElse(null);
        }
        if (v instanceof java.util.Collection<?> list) {
            JsonArray a = new JsonArray();
            for (Object x : list) {
                if (a.size() >= 16) break;
                JsonElement e = encodeValue(x, ops, depth + 1);
                if (e != null) a.add(e);
            }
            return a.isEmpty() ? null : a;
        }
        if (v instanceof String || v instanceof Enum<?> || v instanceof net.minecraft.world.item.crafting.RecipeType<?>) return null;
        for (Class<?> c = v.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field cf = c.getField("CODEC");
                if (java.lang.reflect.Modifier.isStatic(cf.getModifiers()) && cf.get(null) instanceof com.mojang.serialization.Codec codec) {
                    JsonElement e = (JsonElement) codec.encodeStart(ops, v).result().orElse(null);
                    if (e != null) return e;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // no public CODEC here
            }
        }
        try {
            java.lang.reflect.Method get = v.getClass().getMethod("get");
            if (get.getParameterCount() == 0 && ItemStack.class.isAssignableFrom(get.getReturnType())) {
                return encodeValue(get.invoke(v), ops, depth + 1);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // not a lazy item stack
        }
        return null;
    }

    /** A registered fluid that is not also an item id, and not empty. */
    static boolean isFluid(ResourceLocation rl) {
        return BuiltInRegistries.FLUID.containsKey(rl) && !BuiltInRegistries.ITEM.containsKey(rl) && !rl.getPath().equals("empty");
    }

    /** Walks recipe JSON; item and fluid ids under output-like keys are outputs, others are inputs. */
    private static void collectIds(JsonElement el, boolean underOutput, Set<String> outs, Set<String> ins, String ns) {
        if (el.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
                boolean out = underOutput || OUTPUT_KEY.matcher(e.getKey()).matches();
                JsonElement v = e.getValue();
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
                    // A fluid by-product named by its key, with the amount as value (IE's coke oven: "creosote": 500).
                    ResourceLocation rl = ResourceLocation.tryParse(ns + ":" + e.getKey());
                    if (rl != null && isFluid(rl)) outs.add(rl.toString());
                    continue;
                }
                if (e.getKey().equals("tag") && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
                    // A fluid tag ({"tag": "c:creosote", "amount": 8}): its fluids.
                    List<String> fl = fluidTag(v.getAsString());
                    if (!fl.isEmpty()) {
                        (out ? outs : ins).addAll(fl);
                        continue;
                    }
                }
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
                    collectIds(v, out, outs, ins, ns);
                }
            }
        } else if (el.isJsonArray()) {
            for (JsonElement x : el.getAsJsonArray()) collectIds(x, underOutput, outs, ins, ns);
        }
    }

    /** The fluids of a fluid tag (up to 8), empty if there is no such tag. */
    static List<String> fluidTag(String tag) {
        List<String> out = new ArrayList<>();
        ResourceLocation rl = ResourceLocation.tryParse(tag.replaceFirst("^#", ""));
        if (rl == null) return out;
        var t = BuiltInRegistries.FLUID.getTag(net.minecraft.tags.TagKey.create(net.minecraft.core.registries.Registries.FLUID, rl));
        if (t.isEmpty()) return out;
        for (var h : t.get()) {
            if (out.size() >= 8) break;
            ResourceLocation id = BuiltInRegistries.FLUID.getKey(h.value());
            // Source fluids only: "flowing_*" variants are not what tanks hold.
            if (isFluid(id) && !id.getPath().startsWith("flowing")) out.add(id.toString());
        }
        return out;
    }

    /** Fluid ids of a {"id"|"fluid": id} or {"tag": fluid tag} object. */
    private static List<String> fluidIds(JsonObject o) {
        for (String k : new String[] {"id", "fluid"}) {
            if (o.get(k) instanceof com.google.gson.JsonPrimitive pr && pr.isString()) {
                ResourceLocation rl = ResourceLocation.tryParse(pr.getAsString());
                if (rl != null && isFluid(rl)) return List.of(rl.toString());
            }
        }
        if (o.get("tag") instanceof com.google.gson.JsonPrimitive pr && pr.isString()) return fluidTag(pr.getAsString());
        return List.of();
    }

    /**
     * How many mB of a fluid a recipe makes: an object naming it ({"id": ..., "amount": n}, a fluid tag holding it), or
     * a key named after it with a number (IE's "creosote": 500). 0 when not found.
     */
    static int fluidAmount(JsonElement el, String fluid, String ns) {
        if (el.isJsonArray()) {
            for (JsonElement x : el.getAsJsonArray()) {
                int n = fluidAmount(x, fluid, ns);
                if (n > 0) return n;
            }
        } else if (el.isJsonObject()) {
            JsonObject o = el.getAsJsonObject();
            int own = Math.max(intOf(o, "amount"), intOf(o, "count"));
            if (own > 0) {
                // The fluid named here, or by a wrapped child (NuclearCraft: {"ingredient": {"fluid": id}, "amount": 144}).
                boolean names = fluidIds(o).contains(fluid);
                for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                    if (!names && e.getValue() instanceof JsonObject child) names = fluidIds(child).contains(fluid);
                }
                if (names) return own;
            }
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                JsonElement v = e.getValue();
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() && fluid.equals(ns + ":" + e.getKey())) return v.getAsInt();
                int n = fluidAmount(v, fluid, ns);
                if (n > 0) return n;
            }
        }
        return 0;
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
            ResourceLocation firstRl = ResourceLocation.tryParse(first);
            if (firstRl != null && isFluid(firstRl) && e.json() != null) {
                String ns = e.type().contains(":") ? e.type().substring(0, e.type().indexOf(':')) : "minecraft";
                o.add("result", dev.allay.bridge.Json.obj("id", first, "count", Math.max(1, fluidAmount(e.json(), first, ns)), "fluid", true));
            } else {
                o.add("result", dev.allay.bridge.Json.obj("id", first, "count", e.json() == null ? 1 : outputCount(e.json(), first, false)));
            }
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
            JsonArray fromJson = machineIngredients(e.json(), other, RecipeIndex::isItem, id -> tagItems(id, 8), RecipeIndex::fluidTag);
            // A fluid the recipe makes (the fermenter's {"fluid": ...}) is not an input.
            for (int i = other.size() - 1; i >= 0; i--) {
                if (other.get(i) instanceof JsonObject x && x.has("fluid") && e.outputs().contains(x.get("fluid").getAsString())) other.remove(i);
            }
            // Non-item inputs (fluids, chemicals) are kept either way: getIngredients never lists them. Ids of unknown kind
            // only when the JSON's inputs are used.
            if (fromJson.size() > ings.size()) {
                ings = fromJson;
            } else {
                for (int i = other.size() - 1; i >= 0; i--) if (other.get(i) instanceof JsonObject x && x.has("fluid_or_other")) other.remove(i);
            }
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
        return machineIngredients(json, other, isItem, tagItems, t -> List.of());
    }

    /** As above, with {@code fluidTags} naming the fluids of a fluid tag (inputs like {"tag": "c:creosote", "amount": 8}). */
    static JsonArray machineIngredients(JsonElement json, JsonArray other, java.util.function.Predicate<String> isItem,
            java.util.function.Function<String, List<String>> tagItems, java.util.function.Function<String, List<String>> fluidTags) {
        JsonArray out = new JsonArray();
        if (!json.isJsonObject()) return out;
        for (Map.Entry<String, JsonElement> e : json.getAsJsonObject().entrySet()) {
            if (e.getKey().equals("type") || OUTPUT_KEY.matcher(e.getKey()).matches()) continue;
            int before = out.size();
            addMachineInput(e.getValue(), 1, out, other, isItem, tagItems, fluidTags, 0);
            // A catalyst (IE's refinery: a silver plate) stays in the machine: needed once, not used up.
            if (e.getKey().toLowerCase(java.util.Locale.ROOT).contains("catalyst")) {
                for (int i = before; i < out.size(); i++) out.get(i).getAsJsonObject().addProperty("kept", true);
            }
        }
        return out;
    }

    private static void addMachineInput(JsonElement v, int outerCount, JsonArray out, JsonArray other,
            java.util.function.Predicate<String> isItem, java.util.function.Function<String, List<String>> tagItems,
            java.util.function.Function<String, List<String>> fluidTags, int depth) {
        if (depth > 4) return;
        if (v.isJsonArray()) {
            for (JsonElement x : v.getAsJsonArray()) addMachineInput(x, outerCount, out, other, isItem, tagItems, fluidTags, depth + 1);
            return;
        }
        if (!v.isJsonObject()) return;
        JsonObject o = v.getAsJsonObject();
        int count = Math.max(outerCount, Math.max(intOf(o, "count"), intOf(o, "amount")));
        if (o.get("children") instanceof JsonArray children) {
            // A compound ingredient (NeoForge's "neoforge:compound"): its children are alternatives for one input.
            JsonArray items = new JsonArray();
            List<String> fluids = new ArrayList<>();
            for (JsonElement child : children) {
                JsonArray cOut = new JsonArray();
                JsonArray cOther = new JsonArray();
                addMachineInput(child, count, cOut, cOther, isItem, tagItems, fluidTags, depth + 1);
                for (JsonElement a : cOut) for (JsonElement i : a.getAsJsonObject().getAsJsonArray("items")) if (items.size() < 8) items.add(i);
                for (JsonElement a : cOther) {
                    JsonObject x = a.getAsJsonObject();
                    if (x.has("fluid")) fluids.add(x.get("fluid").getAsString());
                    if (x.has("alternatives")) for (JsonElement f : x.getAsJsonArray("alternatives")) fluids.add(f.getAsString());
                }
            }
            if (!items.isEmpty()) {
                JsonObject ing = new JsonObject();
                ing.add("items", items);
                if (count > 1) ing.addProperty("count", count);
                out.add(ing);
            } else if (!fluids.isEmpty()) {
                other.add(fluidInput(fluids.stream().distinct().toList(), null, count));
            }
            return;
        }
        if (o.has("ingredient") || o.has("basePredicate")) {
            // "basePredicate" + "count": Immersive Engineering's sized ingredient.
            JsonElement inner = o.has("ingredient") ? o.get("ingredient") : o.get("basePredicate");
            if (inner.isJsonArray()) {
                // A list under "ingredient" holds alternatives for one input: merge them.
                JsonArray alts = new JsonArray();
                addMachineInput(inner, count, alts, other, isItem, tagItems, fluidTags, depth + 1);
                if (alts.isEmpty()) return;
                JsonObject ing = new JsonObject();
                JsonArray items = new JsonArray();
                for (JsonElement a : alts) for (JsonElement i : a.getAsJsonObject().getAsJsonArray("items")) if (items.size() < 8) items.add(i);
                ing.add("items", items);
                if (count > 1) ing.addProperty("count", count);
                out.add(ing);
            } else {
                addMachineInput(inner, count, out, other, isItem, tagItems, fluidTags, depth + 1);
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
        if (tag != null) {
            List<String> fluids = fluidTags.apply(tag);
            if (!fluids.isEmpty()) {
                other.add(fluidInput(fluids, tag.replaceFirst("^#", ""), count));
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

    /** A fluid input: the first fluid, the others as alternatives (a tag or compound ingredient), and the amount. */
    private static JsonObject fluidInput(List<String> fluids, @Nullable String tag, int amount) {
        JsonObject x = new JsonObject();
        x.addProperty("fluid", fluids.get(0));
        if (fluids.size() > 1) x.add("alternatives", dev.allay.bridge.Json.strings(fluids));
        if (tag != null) x.addProperty("tag", tag);
        if (amount > 1) x.addProperty("amount", amount);
        return x;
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

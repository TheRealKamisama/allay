package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.Block;
import net.neoforged.fml.ModList;
import net.neoforged.neoforgespi.language.IModInfo;
import org.jetbrains.annotations.Nullable;

/** Registry lookups: find ids for things by name, list tag members and loaded mods, describe items. */
public final class RegistryApi {
    private RegistryApi() {}

    /** Client side can provide richer tooltips (shift-details, client-only lines). Set by AllayClient. */
    public static volatile @Nullable TooltipProvider tooltips;

    public interface TooltipProvider {
        List<String> lines(ItemStack stack, boolean advanced);
    }

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("registry.search")
                .desc("Find ids of items/blocks/fluids/entities by display name or id fragment, e.g. 'steel ingot', "
                        + "'macerator'. Use this whenever you don't know a modded id.")
                .params(Schema.object()
                        .req("query", Schema.str(), "Words to look for (all must match)")
                        .opt("kind", Schema.choice("item", "item", "block", "fluid", "entity"), "Registry to search")
                        .opt("mod", Schema.str(), "Only this namespace, e.g. 'mekanism'")
                        .opt("limit", Schema.integer(1, 100, 25), "Max results"))
                .handler(RegistryApi::search));

        r.register(RpcMethod.<Ctx>builder("registry.tag")
                .desc("List the items (or blocks) in a tag, e.g. 'c:ingots/steel' or 'minecraft:logs'.")
                .params(Schema.object()
                        .req("tag", Schema.str(), "Tag id, with or without leading #")
                        .opt("kind", Schema.choice("item", "item", "block"), "Tag registry")
                        .opt("limit", Schema.integer(1, 500, 64), "Max results"))
                .handler(RegistryApi::tag));

        r.register(RpcMethod.<Ctx>builder("registry.mods")
                .desc("Installed mods (id, name, version). Use to learn what a modpack contains.")
                .params(Schema.object().opt("query", Schema.str(), "Filter by id or name substring"))
                .need(RpcMethod.Need.NONE)
                .handler(RegistryApi::mods));

        r.register(RpcMethod.<Ctx>builder("item.info")
                .desc("Everything about an item type: name, tooltip text (often explains modded mechanics), tags, "
                        + "stack size, durability, placed block, food, furnace fuel value, rarity and owning mod.")
                .params(Schema.object()
                        .req("item", Schema.str(), "Item id")
                        .opt("tags", Schema.bool(true), "Include tags"))
                .handler(RegistryApi::itemInfo));
    }

    static JsonObject search(Ctx c) {
        String[] words = c.p().str("query").toLowerCase(Locale.ROOT).trim().split("\\s+");
        String kind = c.p().str("kind", "item");
        String mod = c.p().optStr("mod");
        int limit = c.p().integer("limit", 25, 1, 100);

        record Hit(String id, String name, int score) {}
        List<Hit> hits = new ArrayList<>();
        java.util.function.BiConsumer<ResourceLocation, String> consider = (rl, name) -> {
            if (mod != null && !rl.getNamespace().equals(mod)) return;
            String id = rl.toString();
            String lname = name.toLowerCase(Locale.ROOT);
            int score = 0;
            for (String w : words) {
                if (lname.contains(w)) score += lname.equals(w) ? 6 : 3;
                else if (id.contains(w)) score += 2;
                else return;
            }
            if (rl.getNamespace().equals("minecraft")) score += 1; // gentle tie-break towards vanilla
            hits.add(new Hit(id, name, score));
        };
        switch (kind) {
            case "item" -> BuiltInRegistries.ITEM.entrySet().forEach(e -> consider.accept(e.getKey().location(), e.getValue().getDescription().getString()));
            case "block" -> BuiltInRegistries.BLOCK.entrySet().forEach(e -> consider.accept(e.getKey().location(), e.getValue().getName().getString()));
            case "fluid" -> BuiltInRegistries.FLUID.entrySet().forEach(e -> consider.accept(e.getKey().location(), e.getValue().getFluidType().getDescription().getString()));
            case "entity" -> BuiltInRegistries.ENTITY_TYPE.entrySet().forEach(e -> consider.accept(e.getKey().location(), e.getValue().getDescription().getString()));
            default -> throw RpcException.invalidParams("kind must be item, block, fluid or entity");
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed().thenComparing(Hit::id));
        JsonArray out = new JsonArray();
        for (Hit h : hits.subList(0, Math.min(limit, hits.size()))) out.add(Json.obj("id", h.id, "name", h.name));
        return Json.obj("results", out, "total", hits.size());
    }

    static JsonObject tag(Ctx c) {
        String raw = c.p().str("tag");
        ResourceLocation id = Lookup.rl(raw.startsWith("#") ? raw.substring(1) : raw);
        int limit = c.p().integer("limit", 64, 1, 500);
        List<String> ids = new ArrayList<>();
        if (c.p().str("kind", "item").equals("block")) {
            BuiltInRegistries.BLOCK.getTag(TagKey.create(Registries.BLOCK, id))
                    .ifPresent(set -> addAll(set, ids, b -> BuiltInRegistries.BLOCK.getKey(b).toString()));
        } else {
            BuiltInRegistries.ITEM.getTag(TagKey.create(Registries.ITEM, id))
                    .ifPresent(set -> addAll(set, ids, i -> BuiltInRegistries.ITEM.getKey(i).toString()));
        }
        JsonObject o = new JsonObject();
        o.addProperty("tag", id.toString());
        o.add("items", Json.strings(ids.subList(0, Math.min(limit, ids.size()))));
        o.addProperty("total", ids.size());
        return o;
    }

    private static <T> void addAll(HolderSet.Named<T> set, List<String> out, java.util.function.Function<T, String> name) {
        for (Holder<T> h : set) out.add(name.apply(h.value()));
    }

    static JsonObject mods(Ctx c) {
        String q = c.p().str("query", "").toLowerCase(Locale.ROOT);
        JsonArray arr = new JsonArray();
        for (IModInfo m : ModList.get().getMods()) {
            if (!q.isEmpty() && !m.getModId().contains(q) && !m.getDisplayName().toLowerCase(Locale.ROOT).contains(q)) continue;
            arr.add(Json.obj("id", m.getModId(), "name", m.getDisplayName(), "version", m.getVersion().toString()));
        }
        return Json.obj("mods", arr, "total", arr.size());
    }

    static JsonObject itemInfo(Ctx c) {
        Item item = Lookup.item(c.p().str("item"));
        ItemStack stack = new ItemStack(item);
        JsonObject o = new JsonObject();
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(item);
        o.addProperty("id", id.toString());
        o.addProperty("name", stack.getHoverName().getString());
        ModList.get().getModContainerById(id.getNamespace()).ifPresent(m -> o.addProperty("mod", m.getModInfo().getDisplayName()));
        o.add("tooltip", Json.strings(tooltip(c, stack)));
        o.addProperty("max_stack", stack.getMaxStackSize());
        if (stack.isDamageableItem()) o.addProperty("max_damage", stack.getMaxDamage());
        if (item instanceof BlockItem bi) {
            Block b = bi.getBlock();
            o.addProperty("places_block", BuiltInRegistries.BLOCK.getKey(b).toString());
        }
        // A filled container (a bucket of creosote): its fluid, and what is left once emptied.
        try {
            var held = net.neoforged.neoforge.fluids.FluidUtil.getFluidContained(stack);
            if (held.isPresent() && !held.get().isEmpty()) {
                JsonObject fl = Ser.fluid(held.get());
                var h = net.neoforged.neoforge.fluids.FluidUtil.getFluidHandler(stack.copy());
                if (h.isPresent()) {
                    h.get().drain(Integer.MAX_VALUE, net.neoforged.neoforge.fluids.capability.IFluidHandler.FluidAction.EXECUTE);
                    ItemStack empty = h.get().getContainer();
                    if (!empty.isEmpty()) fl.addProperty("empty_container", Ser.id(empty));
                }
                o.add("fluid", fl);
            }
        } catch (RuntimeException ignored) {
            // a container whose handler needs a world
        }
        FoodProperties food = stack.getFoodProperties(null);
        if (food != null) o.add("food", Json.obj("nutrition", food.nutrition(), "saturation", food.saturation()));
        try {
            int burn = stack.getBurnTime(RecipeType.SMELTING);
            if (burn > 0) o.addProperty("fuel_ticks", burn);
        } catch (RuntimeException ignored) {
            // some mods compute burn time from client-only state
        }
        o.addProperty("rarity", Ser.lower(stack.getRarity()));
        if (c.p().bool("tags", true)) {
            List<String> tags = new ArrayList<>();
            stack.getTags().forEach(t -> tags.add("#" + t.location()));
            o.add("tags", Json.strings(tags));
        }
        return o;
    }

    static List<String> tooltip(Ctx c, ItemStack stack) {
        TooltipProvider tp = tooltips;
        if (tp != null && c.level().isClientSide()) {
            try {
                return tp.lines(stack, true);
            } catch (Throwable ignored) {
                // fall through to the generic path
            }
        }
        List<String> out = new ArrayList<>();
        try {
            for (Component line : stack.getTooltipLines(Item.TooltipContext.of(c.level()), null, TooltipFlag.NORMAL)) {
                out.add(line.getString());
            }
        } catch (Throwable t) {
            // Some mods touch client classes in appendHoverText; on a dedicated server that throws.
            out.add(stack.getHoverName().getString());
        }
        return out;
    }
}

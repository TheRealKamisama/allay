package dev.allay.api;

import dev.allay.bridge.RpcException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** Resolves ids, tags and patterns given by agents. */
public final class Lookup {
    private Lookup() {}

    public static ResourceLocation rl(String s) {
        ResourceLocation r = ResourceLocation.tryParse(s.trim().toLowerCase(Locale.ROOT));
        if (r == null) throw RpcException.invalidParams("not a valid id: " + s);
        return r;
    }

    public static Item item(String id) {
        ResourceLocation r = rl(id);
        return BuiltInRegistries.ITEM.getOptional(r)
                .orElseThrow(() -> RpcException.invalidParams("unknown item " + id + " (use registry_search to find ids)"));
    }

    public static Block block(String id) {
        ResourceLocation r = rl(id);
        return BuiltInRegistries.BLOCK.getOptional(r)
                .orElseThrow(() -> RpcException.invalidParams("unknown block " + id + " (use registry_search to find ids)"));
    }

    /**
     * Block matcher from specs; any spec matching is a match. Spec forms:
     * {@code minecraft:iron_ore} (exact id), {@code #c:ores} (block tag), {@code *ore*} or {@code ore} (substring of the id).
     */
    public static Predicate<BlockState> blocks(List<String> specs) {
        if (specs.isEmpty()) return s -> !s.isAir();
        List<Predicate<BlockState>> ps = new ArrayList<>();
        for (String raw : specs) {
            String spec = raw.trim().toLowerCase(Locale.ROOT);
            if (spec.startsWith("#")) {
                TagKey<Block> tag = TagKey.create(Registries.BLOCK, rl(spec.substring(1)));
                // An unknown tag would silently match nothing, which reads as "there is none around".
                if (BuiltInRegistries.BLOCK.getTag(tag).isEmpty())
                    throw RpcException.invalidParams("unknown block tag " + spec + " (registry_search kind=block finds ids)");
                ps.add(s -> s.is(tag));
            } else if (spec.contains("*") || !spec.contains(":")) {
                String needle = spec.replace("*", "");
                ps.add(s -> Ser.id(s).contains(needle));
            } else {
                Block b = block(spec);
                ps.add(s -> s.is(b));
            }
        }
        return s -> {
            for (Predicate<BlockState> p : ps) if (p.test(s)) return true;
            return false;
        };
    }

    /** Item matcher with the same spec forms as {@link #blocks}. */
    public static Predicate<ItemStack> items(List<String> specs) {
        if (specs.isEmpty()) return s -> !s.isEmpty();
        List<Predicate<ItemStack>> ps = new ArrayList<>();
        for (String raw : specs) {
            String spec = raw.trim().toLowerCase(Locale.ROOT);
            if (spec.startsWith("#")) {
                TagKey<Item> tag = TagKey.create(Registries.ITEM, rl(spec.substring(1)));
                if (BuiltInRegistries.ITEM.getTag(tag).isEmpty())
                    throw RpcException.invalidParams("unknown item tag " + spec + " (registry_tag lists a tag's members)");
                ps.add(s -> s.is(tag));
            } else if (spec.contains("*") || !spec.contains(":")) {
                String needle = spec.replace("*", "");
                ps.add(s -> Ser.id(s).contains(needle) || s.getHoverName().getString().toLowerCase(Locale.ROOT).contains(needle));
            } else {
                Item it = item(spec);
                ps.add(s -> s.is(it));
            }
        }
        return s -> {
            for (Predicate<ItemStack> p : ps) if (p.test(s)) return true;
            return false;
        };
    }
}

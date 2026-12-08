package dev.allay.adapters;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Data-driven machine adapters: JSON files that give names to a machine's menu slots, synced menu integers and NBT
 * fields, so agents read "cook_progress: 120/200" instead of "data[2] = 120". Built-in adapters ship in the jar
 * ({@code /allay_adapters}); pack makers and players add more in {@code config/allaymcp/adapters/*.json}.
 *
 * <pre>{@code
 * {
 *   "id": "minecraft:furnace",
 *   "blocks": ["minecraft:furnace", "minecraft:blast_furnace"],   // block ids (or "ns:*")
 *   "menus": ["minecraft:furnace", "minecraft:blast_furnace"],    // menu type ids (or "ns:*")
 *   "slots": {"0": "input", "1": "fuel", "2": "output"},
 *   "data": {"0": "fuel_left", "1": "fuel_total", "2": "progress", "3": "progress_total"},
 *   "nbt": {"fuel_left_ticks": "BurnTime", "first_input": "Items[0].id"},
 *   "notes": "Put items in input and fuel in fuel; output collects in slot 2."
 * }
 * }</pre>
 */
public final class Adapters {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/adapters");
    private static final List<String> BUILTIN = List.of("vanilla_furnaces", "vanilla_brewing_stand", "vanilla_campfires",
            "ftbstuff_water_strainer", "ftbstuff_tempered_jar", "immersiveengineering_coke_oven",
            "immersiveengineering_alloy_kiln", "immersiveengineering_blast_furnace");

    public record Adapter(String id, List<String> blocks, List<String> menus, JsonObject slots, JsonObject data, JsonObject nbt,
                          String notes, String origin) {
        boolean matches(List<String> patterns, String id) {
            for (String p : patterns) {
                if (p.equals(id) || (p.endsWith(":*") && id.startsWith(p.substring(0, p.length() - 1)))) return true;
            }
            return false;
        }
    }

    private static volatile List<Adapter> adapters = List.of();
    private static volatile List<String> errors = List.of();

    private Adapters() {}

    public static List<Adapter> all() {
        return adapters;
    }

    public static List<String> errors() {
        return errors;
    }

    public static synchronized void reload(Path configDir) {
        List<Adapter> out = new ArrayList<>();
        List<String> errs = new ArrayList<>();
        for (String name : BUILTIN) {
            try (InputStream in = Adapters.class.getResourceAsStream("/allay_adapters/" + name + ".json")) {
                if (in == null) continue;
                out.add(parse(JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)), "builtin:" + name));
            } catch (Exception e) {
                errs.add("builtin " + name + ": " + e.getMessage());
            }
        }
        Path dir = configDir.resolve("allaymcp/adapters");
        if (Files.isDirectory(dir)) {
            try (Stream<Path> files = Files.list(dir)) {
                for (Path f : files.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                    try {
                        JsonElement root = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8));
                        // A file may hold one adapter or an array of them.
                        if (root.isJsonArray()) for (JsonElement e : root.getAsJsonArray()) out.add(parse(e, f.getFileName().toString()));
                        else out.add(parse(root, f.getFileName().toString()));
                    } catch (Exception e) {
                        errs.add(f.getFileName() + ": " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                errs.add("adapters folder: " + e.getMessage());
            }
        }
        // Later (user) adapters override earlier (built-in) ones with the same id.
        java.util.LinkedHashMap<String, Adapter> byId = new java.util.LinkedHashMap<>();
        for (Adapter a : out) byId.put(a.id(), a);
        adapters = List.copyOf(byId.values());
        errors = List.copyOf(errs);
        if (!errs.isEmpty()) LOG.warn("Adapter problems: {}", errs);
    }

    static Adapter parse(JsonElement e, String origin) {
        JsonObject o = e.getAsJsonObject();
        if (!o.has("id")) throw new IllegalArgumentException("adapter needs an 'id'");
        return new Adapter(o.get("id").getAsString(), strings(o, "blocks"), strings(o, "menus"), obj(o, "slots"), obj(o, "data"),
                obj(o, "nbt"), o.has("notes") ? o.get("notes").getAsString() : "", origin);
    }

    private static List<String> strings(JsonObject o, String key) {
        List<String> l = new ArrayList<>();
        if (o.has(key)) for (JsonElement e : o.getAsJsonArray(key)) l.add(e.getAsString());
        return l;
    }

    private static JsonObject obj(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonObject() ? o.getAsJsonObject(key) : new JsonObject();
    }

    public static @Nullable Adapter forBlock(String blockId) {
        for (Adapter a : adapters) if (a.matches(a.blocks(), blockId)) return a;
        return null;
    }

    public static @Nullable Adapter forMenu(String menuType) {
        for (Adapter a : adapters) if (a.matches(a.menus(), menuType)) return a;
        return null;
    }

    /** Named menu data values: {"progress": 120, ...}. */
    public static JsonObject labelData(Adapter a, int[] data) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, JsonElement> e : a.data().entrySet()) {
            try {
                int i = Integer.parseInt(e.getKey());
                if (i >= 0 && i < data.length) o.addProperty(e.getValue().getAsString(), data[i]);
            } catch (NumberFormatException ignored) {
                // bad index in user file
            }
        }
        return o;
    }

    public static @Nullable String slotRole(Adapter a, int slot) {
        JsonElement e = a.slots().get(Integer.toString(slot));
        return e == null ? null : e.getAsString();
    }

    /**
     * Named NBT fields. Each value is a path like {@code Energy.stored}, {@code Items[0].id} or {@code Items[Slot=2].id}
     * (the list element whose {@code Slot} is 2), or {@code {"path": ..., "when": <path>}} to show the field only while
     * another path exists (a campfire's cook time only while an item lies at that position).
     */
    public static JsonObject nbtFields(Adapter a, CompoundTag root) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, JsonElement> e : a.nbt().entrySet()) {
            String pathSpec;
            if (e.getValue().isJsonObject()) {
                JsonObject spec = e.getValue().getAsJsonObject();
                if (!spec.has("path")) continue;
                if (spec.has("when") && path(root, spec.get("when").getAsString()) == null) continue;
                pathSpec = spec.get("path").getAsString();
            } else {
                pathSpec = e.getValue().getAsString();
            }
            Tag t = path(root, pathSpec);
            if (t == null) continue;
            if (t instanceof NumericTag n) o.addProperty(e.getKey(), n.getAsNumber());
            else o.addProperty(e.getKey(), t.getAsString());
        }
        return o;
    }

    static @Nullable Tag path(Tag root, String path) {
        Tag cur = root;
        for (String part : path.split("\\.")) {
            String name = part;
            List<String> idx = new ArrayList<>();
            int b = part.indexOf('[');
            if (b >= 0) {
                name = part.substring(0, b);
                for (String s : part.substring(b + 1).split("\\[")) idx.add(s.replace("]", "").trim());
            }
            if (!name.isEmpty()) {
                if (!(cur instanceof CompoundTag c) || !c.contains(name)) return null;
                cur = c.get(name);
            }
            for (String sel : idx) {
                int eq = sel.indexOf('=');
                if (eq > 0) { // [Key=value]: the first compound in the list whose Key reads as value
                    if (!(cur instanceof ListTag l)) return null;
                    String key = sel.substring(0, eq).trim(), want = sel.substring(eq + 1).trim();
                    Tag found = null;
                    for (Tag el : l) {
                        if (el instanceof CompoundTag c && c.contains(key) && matchesValue(c.get(key), want)) {
                            found = el;
                            break;
                        }
                    }
                    if (found == null) return null;
                    cur = found;
                    continue;
                }
                int i;
                try {
                    i = Integer.parseInt(sel);
                } catch (NumberFormatException ex) {
                    return null;
                }
                // Lists and number arrays alike (a campfire's CookingTimes is an int array).
                if (!(cur instanceof net.minecraft.nbt.CollectionTag<?> l) || i < 0 || i >= l.size()) return null;
                cur = l.get(i);
            }
        }
        return cur;
    }

    private static boolean matchesValue(Tag t, String want) {
        if (t instanceof NumericTag n) {
            try {
                return n.getAsDouble() == Double.parseDouble(want);
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return t.getAsString().equals(want);
    }
}

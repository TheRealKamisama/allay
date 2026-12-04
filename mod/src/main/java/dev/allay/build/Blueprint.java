package dev.allay.build;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.allay.bridge.RpcException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

/**
 * A structure to build or check, relative to an origin. Two input forms:
 * <pre>{@code
 * {"legend": {"#": "minecraft:cobblestone", "S": "minecraft:oak_stairs[facing=north]", "_": "minecraft:air"},
 *  "layers": {"0": ["###", "#.#", "###"], "1": ["S.S"]}}      // rows = z, columns = x; '.' or ' ' = don't care
 * {"blocks": [{"x": 0, "y": 0, "z": 0, "block": "minecraft:furnace[facing=south]"}]}
 * }</pre>
 * The layers form is what world_scan mode=layers returns (its "y=N" keys are accepted, as absolute or relative).
 */
public final class Blueprint {
    public static final int MAX_BLOCKS = 4096;

    public record Entry(BlockPos rel, BlockState state) {}

    private final List<Entry> entries;

    private Blueprint(List<Entry> entries) {
        this.entries = entries;
    }

    public List<Entry> entries() {
        return entries;
    }

    public static BlockState parseState(String spec) {
        try {
            return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK.asLookup(), spec, false).blockState();
        } catch (CommandSyntaxException e) {
            throw RpcException.invalidParams("bad block state '" + spec + "': " + e.getMessage());
        }
    }

    public static Blueprint parse(JsonObject o) {
        List<Entry> out = new ArrayList<>();
        if (o.has("blocks")) {
            for (JsonElement e : o.getAsJsonArray("blocks")) {
                JsonObject b = e.getAsJsonObject();
                out.add(new Entry(new BlockPos(b.get("x").getAsInt(), b.get("y").getAsInt(), b.get("z").getAsInt()), parseState(b.get("block").getAsString())));
                if (out.size() > MAX_BLOCKS) throw RpcException.invalidParams("blueprint larger than " + MAX_BLOCKS + " blocks");
            }
        } else if (o.has("layers") && o.has("legend")) {
            Map<Character, BlockState> legend = new HashMap<>();
            for (var e : o.getAsJsonObject("legend").entrySet()) {
                if (e.getKey().length() != 1) throw RpcException.invalidParams("legend keys must be single characters");
                String spec = e.getValue().getAsString();
                if (spec.startsWith("air/") || spec.equals("air/filtered")) continue; // world_scan's "." entry
                legend.put(e.getKey().charAt(0), parseState(spec));
            }
            List<Map.Entry<Integer, JsonElement>> layers = new ArrayList<>();
            for (var e : o.getAsJsonObject("layers").entrySet()) {
                String k = e.getKey().startsWith("y=") ? e.getKey().substring(2) : e.getKey();
                try {
                    layers.add(Map.entry(Integer.parseInt(k.trim()), e.getValue()));
                } catch (NumberFormatException ex) {
                    throw RpcException.invalidParams("layer keys must be y numbers, got '" + e.getKey() + "'");
                }
            }
            layers.sort(Map.Entry.comparingByKey());
            int base = layers.isEmpty() ? 0 : layers.get(0).getKey(); // absolute scan y values become relative
            for (var layer : layers) {
                var rows = layer.getValue().getAsJsonArray();
                for (int z = 0; z < rows.size(); z++) {
                    String row = rows.get(z).getAsString();
                    for (int x = 0; x < row.length(); x++) {
                        char ch = row.charAt(x);
                        if (ch == '.' || ch == ' ') continue;
                        BlockState st = legend.get(ch);
                        if (st == null) throw RpcException.invalidParams("character '" + ch + "' is not in the legend");
                        out.add(new Entry(new BlockPos(x, layer.getKey() - base, z), st));
                        if (out.size() > MAX_BLOCKS) throw RpcException.invalidParams("blueprint larger than " + MAX_BLOCKS + " blocks");
                    }
                }
            }
        } else {
            throw RpcException.invalidParams("blueprint needs 'blocks', or 'legend' + 'layers'");
        }
        // Build order: bottom-up, then rows, so every block has something below or beside it.
        out.sort(Comparator.<Entry>comparingInt(e -> e.rel().getY()).thenComparingInt(e -> e.rel().getZ()).thenComparingInt(e -> e.rel().getX()));
        return new Blueprint(out);
    }

    /** Same block, and same orientation-like properties (facing, axis, half ...); other properties are ignored. */
    public static boolean matches(BlockState have, BlockState want) {
        if (have.getBlock() != want.getBlock()) return want.isAir() && have.isAir();
        for (var prop : want.getProperties()) {
            Class<?> vc = prop.getValueClass();
            String n = prop.getName();
            boolean orientation = vc == net.minecraft.core.Direction.class || vc == net.minecraft.core.Direction.Axis.class
                    || n.equals("half") || n.equals("type") || n.equals("face") || n.equals("rotation");
            if (orientation && have.hasProperty(prop) && !have.getValue(prop).equals(want.getValue(prop))) return false;
        }
        return true;
    }
}

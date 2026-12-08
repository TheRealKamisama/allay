package dev.allay.integration.ie;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.api.Ctx;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.integration.Reflect;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * Immersive Engineering multiblocks through IE's public API (MultiblockHandler), by reflection: what each one is made of,
 * as a blueprint that build_blueprint takes as is, and which block the hammer forms it from. Only registered when IE is
 * loaded. Server side: IE loads the structure templates from the server's data.
 */
public final class IeApi {
    private static final String HANDLER = "blusunrize.immersiveengineering.api.multiblocks.MultiblockHandler";
    private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    private IeApi() {}

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("ie.multiblocks")
                .need(RpcMethod.Need.SERVER)
                .desc("Immersive Engineering multiblocks (coke oven, blast furnace, metal press, crusher ...): id, name and "
                        + "size (x, y, z). Get one's layout with ie_multiblock.")
                .handler(IeApi::list));
        r.register(RpcMethod.<Ctx>builder("ie.multiblock")
                .need(RpcMethod.Need.SERVER)
                .desc("One Immersive Engineering multiblock as a blueprint for build_blueprint (legend + layers, rows = z, "
                        + "columns = x, '.' = any block), its size, and the trigger block to hit with the Engineer's Hammer "
                        + "(relative to the blueprint origin) once it stands.")
                .params(Schema.object().req("id", Schema.str(), "Multiblock id from ie_multiblocks, e.g. immersiveengineering:multiblocks/metal_press"))
                .handler(IeApi::one));
    }

    private static List<?> all() throws ReflectiveOperationException {
        return (List<?>) Reflect.cls(HANDLER).getMethod("getMultiblocks").invoke(null);
    }

    private static Method m(Object mb, String name, Class<?>... args) throws ReflectiveOperationException {
        return Reflect.cls(HANDLER + "$IMultiblock").getMethod(name, args);
    }

    private static Object list(Ctx c) {
        Level level = c.serverLevel();
        JsonArray out = new JsonArray();
        try {
            for (Object mb : all()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", String.valueOf(m(mb, "getUniqueName").invoke(mb)));
                try {
                    Object name = m(mb, "getDisplayName").invoke(mb);
                    if (name instanceof net.minecraft.network.chat.Component comp) o.addProperty("name", comp.getString());
                    Vec3i size = (Vec3i) m(mb, "getSize", Level.class).invoke(mb, level);
                    o.add("size", Json.obj("x", size.getX(), "y", size.getY(), "z", size.getZ()));
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // a template that is not loaded: the id alone still helps
                }
                out.add(o);
            }
        } catch (ReflectiveOperationException e) {
            throw RpcException.failed("ie_unavailable", "could not read Immersive Engineering's multiblocks: " + e);
        }
        return Json.obj("multiblocks", out);
    }

    private static Object one(Ctx c) {
        Level level = c.serverLevel();
        String id = c.p().str("id");
        ResourceLocation rl = ResourceLocation.tryParse(id);
        try {
            Object mb = rl == null ? null : Reflect.cls(HANDLER).getMethod("getByUniqueName", ResourceLocation.class).invoke(null, rl);
            if (mb == null) {
                // Accept a short name ("metal_press") too.
                for (Object x : all()) {
                    if (String.valueOf(m(x, "getUniqueName").invoke(x)).endsWith("/" + id)) mb = x;
                }
            }
            if (mb == null) throw RpcException.failed("not_found", "no multiblock " + id + "; see ie_multiblocks");
            @SuppressWarnings("unchecked")
            List<StructureTemplate.StructureBlockInfo> blocks =
                    (List<StructureTemplate.StructureBlockInfo>) m(mb, "getStructure", Level.class).invoke(mb, level);
            Vec3i size = (Vec3i) m(mb, "getSize", Level.class).invoke(mb, level);
            BlockPos trigger = (BlockPos) m(mb, "getTriggerOffset").invoke(mb);
            return blueprint(String.valueOf(m(mb, "getUniqueName").invoke(mb)), blocks, size, trigger);
        } catch (ReflectiveOperationException e) {
            throw RpcException.failed("ie_unavailable", "could not read the multiblock: " + e);
        }
    }

    static JsonObject blueprint(String id, List<StructureTemplate.StructureBlockInfo> blocks, Vec3i size, BlockPos trigger) {
        Map<String, Character> chars = new LinkedHashMap<>();
        char[][][] grid = new char[size.getY()][size.getZ()][size.getX()];
        for (char[][] layer : grid) for (char[] row : layer) java.util.Arrays.fill(row, '.');
        for (var b : blocks) {
            BlockState st = b.state();
            if (st.isAir() || st.is(Blocks.STRUCTURE_VOID)) continue;
            BlockPos p = b.pos();
            if (p.getY() < 0 || p.getY() >= size.getY() || p.getZ() < 0 || p.getZ() >= size.getZ() || p.getX() < 0 || p.getX() >= size.getX()) continue;
            String spec = BlockStateParser.serialize(st);
            Character ch = chars.get(spec);
            if (ch == null) {
                if (chars.size() >= CHARS.length()) throw RpcException.failed("too_many_states", "the multiblock uses more block states than letters");
                ch = CHARS.charAt(chars.size());
                chars.put(spec, ch);
            }
            grid[p.getY()][p.getZ()][p.getX()] = ch;
        }
        JsonObject legend = new JsonObject();
        chars.forEach((spec, ch) -> legend.addProperty(String.valueOf(ch), spec));
        JsonObject layers = new JsonObject();
        for (int y = 0; y < size.getY(); y++) {
            JsonArray rows = new JsonArray();
            for (int z = 0; z < size.getZ(); z++) rows.add(new String(grid[y][z]));
            layers.add(String.valueOf(y), rows);
        }
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.add("size", Json.obj("x", size.getX(), "y", size.getY(), "z", size.getZ()));
        o.add("blueprint", Json.obj("legend", legend, "layers", layers));
        o.add("trigger", Json.obj("x", trigger.getX(), "y", trigger.getY(), "z", trigger.getZ()));
        o.addProperty("note", "build_blueprint this at an origin, then action_use_block the trigger block (origin + trigger) "
                + "with item=immersiveengineering:hammer on a horizontal face; the structure may expect a particular side, "
                + "so try the faces of the trigger block until one answers success.");
        return o;
    }
}

package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.config.AllayConfig;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Observation of blocks, areas and entities. Works on the client (what the player can see) and the server. */
public final class WorldApi {
    private WorldApi() {}

    private static final String SPEC_HELP =
            "Block specs: exact id 'minecraft:iron_ore', block tag '#c:ores', or substring 'ore' / '*_log'.";

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("world.info")
                .desc("Dimension, time of day, day count, weather, difficulty and online players.")
                .handler(WorldApi::info));

        r.register(RpcMethod.<Ctx>builder("world.block")
                .desc("Inspect one block: id, display name, state properties, block entity type, light, sign text. With nbt=true "
                        + "also the block entity's data (on the client this is only what the server syncs; use "
                        + "world_inspect for authoritative machine contents).")
                .params(Schema.object()
                        .req("pos", Schema.pos(), "Block position")
                        .opt("nbt", Schema.bool(false), "Include block entity data"))
                .handler(WorldApi::block));

        r.register(RpcMethod.<Ctx>builder("world.find")
                .desc("Find the nearest blocks matching specs around the actor (or 'center'). Only loaded chunks are "
                        + "searched. " + SPEC_HELP)
                .params(Schema.object()
                        .req("blocks", Schema.array(Schema.str()), "Block specs to look for")
                        .opt("center", Schema.pos(), "Search center (default: actor position)")
                        .opt("radius", Schema.integer(1, 96, 32), "Horizontal radius")
                        .opt("vertical", Schema.integer(1, 192, 32), "Vertical half-height")
                        .opt("limit", Schema.integer(1, 200, 20), "Max results"))
                .handler(WorldApi::find));

        r.register(RpcMethod.<Ctx>builder("world.scan")
                .desc("Read every block in a box. mode=counts (block id → count), list (positions grouped by id), or "
                        + "layers (one ASCII map per Y level with a legend; best for understanding layouts/builds). "
                        + "Air is omitted. Unloaded chunks are skipped. " + SPEC_HELP)
                .params(Schema.object()
                        .req("from", Schema.pos(), "One corner")
                        .req("to", Schema.pos(), "Opposite corner")
                        .opt("mode", Schema.choice("counts", "counts", "list", "layers"), "Output format")
                        .opt("blocks", Schema.array(Schema.str()), "Only these block specs")
                        .opt("with_state", Schema.bool(false), "list mode: include block state properties"))
                .handler(WorldApi::scan));

        r.register(RpcMethod.<Ctx>builder("world.summary")
                .desc("Cheap overview of the actor's surroundings: environment, most common blocks, nearby block "
                        + "entities (machines, chests ...) and entities. Start here before scanning.")
                .params(Schema.object()
                        .opt("radius", Schema.integer(4, 48, 16), "Horizontal radius")
                        .opt("vertical", Schema.integer(2, 64, 8), "Vertical half-height"))
                .actor()
                .handler(WorldApi::summary));

        r.register(RpcMethod.<Ctx>builder("world.entities")
                .desc("Entities near the actor (or 'center'), nearest first, with type, health, hostility and dropped items.")
                .params(Schema.object()
                        .opt("center", Schema.vec(), "Center (default: actor)")
                        .opt("radius", Schema.number(1, 128, 24), "Radius")
                        .opt("types", Schema.array(Schema.str()), "Filter: entity type ids or substrings, e.g. 'zombie', 'minecraft:item'")
                        .opt("limit", Schema.integer(1, 200, 30), "Max results"))
                .handler(WorldApi::entities));
    }

    // ---- handlers -------------------------------------------------------------------------------------------

    static JsonObject info(Ctx c) {
        Level l = c.level();
        JsonObject o = new JsonObject();
        o.addProperty("dimension", l.dimension().location().toString());
        long dayTime = l.getDayTime();
        o.addProperty("day", dayTime / 24000L);
        o.addProperty("time_of_day", dayTime % 24000L);
        o.addProperty("is_day", l.isDay());
        o.addProperty("raining", l.isRaining());
        o.addProperty("thundering", l.isThundering());
        o.addProperty("difficulty", Ser.lower(l.getDifficulty()));
        JsonArray players = new JsonArray();
        for (var p : l.players()) players.add(p.getName().getString());
        o.add("players_in_dimension", players);
        o.addProperty("min_y", l.getMinBuildHeight());
        o.addProperty("max_y", l.getMaxBuildHeight());
        return o;
    }

    static JsonObject block(Ctx c) {
        Level l = c.level();
        BlockPos pos = pos(c, "pos");
        requireLoaded(l, pos);
        BlockState st = l.getBlockState(pos);
        JsonObject o = Ser.block(st, true);
        o.add("pos", Ser.pos(pos));
        o.addProperty("name", st.getBlock().getName().getString());
        if (st.isAir()) o.addProperty("air", true);
        if (!st.getFluidState().isEmpty())
            o.addProperty("fluid", BuiltInRegistries.FLUID.getKey(st.getFluidState().getType()).toString());
        o.addProperty("light", light(l, pos));
        o.addProperty("sky_light", l.getBrightness(LightLayer.SKY, pos));
        o.addProperty("solid", st.isSolidRender(l, pos));
        float hardness = st.getDestroySpeed(l, pos);
        o.addProperty("hardness", hardness);
        if (hardness < 0) o.addProperty("unbreakable", true);
        o.addProperty("needs_tool", st.requiresCorrectToolForDrops());
        BlockEntity be = l.getBlockEntity(pos);
        if (be != null) {
            o.addProperty("block_entity", BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType()).toString());
            if (be instanceof net.minecraft.world.level.block.entity.SignBlockEntity sign) signText(sign, o);
            if (c.p().bool("nbt", false)) {
                o.add("nbt", Ser.nbt(be.saveWithoutMetadata(l.registryAccess()), 12_000));
                o.addProperty("nbt_source", l.isClientSide() ? "client_sync" : "server");
            }
        }
        return o;
    }

    /** A sign's text, front and back; players write signs, so it is marked untrusted. */
    /**
     * Light as plants and mobs see it now (block light, or sky light dimmed by the time of day and weather). The client
     * level computes its sky darkness only once, when it loads, so it is computed here the way the server does.
     */
    static int light(Level l, BlockPos pos) {
        double rain = 1.0 - l.getRainLevel(1.0F) * 5.0F / 16.0;
        double thunder = 1.0 - l.getThunderLevel(1.0F) * 5.0F / 16.0;
        double day = 0.5 + 2.0 * net.minecraft.util.Mth.clamp(net.minecraft.util.Mth.cos(l.getTimeOfDay(1.0F) * (float) (Math.PI * 2)), -0.25, 0.25);
        int darken = l.dimensionType().hasFixedTime() ? l.getSkyDarken() : (int) ((1.0 - day * rain * thunder) * 11.0);
        return l.getMaxLocalRawBrightness(pos, darken);
    }

    static void signText(net.minecraft.world.level.block.entity.SignBlockEntity sign, JsonObject o) {
        boolean any = false;
        for (boolean front : new boolean[] {true, false}) {
            com.google.gson.JsonArray lines = new com.google.gson.JsonArray();
            for (var line : sign.getText(front).getMessages(false)) lines.add(line.getString());
            if (lines.asList().stream().allMatch(e -> e.getAsString().isBlank())) continue;
            o.add(front ? "sign_front" : "sign_back", lines);
            any = true;
        }
        if (any) o.addProperty("untrusted", true);
        else o.addProperty("sign_blank", true);
    }

    static JsonObject find(Ctx c) {
        Level l = c.level();
        Predicate<BlockState> pred = Lookup.blocks(c.p().strings("blocks"));
        BlockPos center = c.p().has("center") ? pos(c, "center") : c.actor().player().blockPosition();
        int r = c.p().integer("radius", 32, 1, 96);
        int v = c.p().integer("vertical", 32, 1, 192);
        int limit = c.p().integer("limit", 20, 1, 200);
        BlockPos min = center.offset(-r, -v, -r), max = center.offset(r, v, r);

        record Hit(BlockPos pos, BlockState state, double d2) {}
        List<Hit> hits = new ArrayList<>();
        BlockScan.Result res = BlockScan.scan(l, min, max, pred, (p, st) -> {
            if (pred.test(st)) hits.add(new Hit(p.immutable(), st, p.distSqr(center)));
            return hits.size() < 20_000;
        });
        hits.sort(Comparator.comparingDouble(Hit::d2));
        JsonArray out = new JsonArray();
        for (Hit h : hits.subList(0, Math.min(limit, hits.size()))) {
            JsonObject o = Ser.block(h.state, false);
            o.add("pos", Ser.pos(h.pos));
            o.addProperty("distance", Ser.round(Math.sqrt(h.d2)));
            out.add(o);
        }
        JsonObject o = new JsonObject();
        o.add("results", out);
        o.addProperty("total_found", hits.size());
        if (res.unloadedChunks() > 0) o.addProperty("unloaded_chunks_skipped", res.unloadedChunks());
        return o;
    }

    static JsonObject scan(Ctx c) {
        Level l = c.level();
        BlockPos a = pos(c, "from"), b = pos(c, "to");
        BlockPos min = BlockScan.min(a, b), max = BlockScan.max(a, b);
        long vol = BlockScan.volume(min, max);
        int cap = AllayConfig.MAX_SCAN_VOLUME.get();
        if (vol > cap) throw RpcException.invalidParams("box volume " + vol + " exceeds max_scan_volume " + cap + "; scan smaller boxes or use world_find");
        String mode = c.p().str("mode", "counts");
        List<String> specs = c.p().strings("blocks");
        Predicate<BlockState> pred = specs.isEmpty() ? (s -> !s.isAir()) : Lookup.blocks(specs);
        boolean withState = c.p().bool("with_state", false);

        JsonObject out = new JsonObject();
        out.add("from", Ser.pos(min));
        out.add("to", Ser.pos(max));
        switch (mode) {
            case "counts" -> {
                Map<String, Integer> counts = new HashMap<>();
                BlockScan.Result res = BlockScan.scan(l, min, max, specs.isEmpty() ? null : pred, (p, st) -> {
                    if (pred.test(st)) counts.merge(Ser.id(st), 1, Integer::sum);
                    return true;
                });
                out.add("counts", sortedCounts(counts, 500));
                addScanInfo(out, res);
            }
            case "list" -> {
                Map<String, JsonArray> byId = new LinkedHashMap<>();
                int[] n = {0};
                BlockScan.Result res = BlockScan.scan(l, min, max, specs.isEmpty() ? null : pred, (p, st) -> {
                    if (!pred.test(st)) return true;
                    String key = withState && !st.getProperties().isEmpty() ? Ser.id(st) + Ser.props(st) : Ser.id(st);
                    JsonArray xyz = new JsonArray();
                    xyz.add(p.getX());
                    xyz.add(p.getY());
                    xyz.add(p.getZ());
                    byId.computeIfAbsent(key, k -> new JsonArray()).add(xyz);
                    return ++n[0] < 4000;
                });
                JsonObject blocks = new JsonObject();
                byId.forEach(blocks::add);
                out.add("blocks", blocks);
                out.addProperty("format", "blocks: {id: [[x,y,z], ...]}");
                addScanInfo(out, res);
            }
            case "layers" -> layers(l, min, max, pred, out);
            default -> throw RpcException.invalidParams("mode must be counts, list or layers");
        }
        return out;
    }

    /** One char grid per Y level; rows are Z (north→south), columns X (west→east). */
    private static void layers(Level l, BlockPos min, BlockPos max, Predicate<BlockState> pred, JsonObject out) {
        int w = max.getX() - min.getX() + 1, d = max.getZ() - min.getZ() + 1;
        if (w > 48 || d > 48 || max.getY() - min.getY() + 1 > 32) {
            throw RpcException.invalidParams("layers mode is limited to 48x32x48 boxes");
        }
        String symbols = "#=+%@$&*ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        Map<String, Character> legend = new LinkedHashMap<>();
        JsonObject layers = new JsonObject();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int y = min.getY(); y <= max.getY(); y++) {
            JsonArray rows = new JsonArray();
            boolean any = false;
            for (int z = min.getZ(); z <= max.getZ(); z++) {
                StringBuilder row = new StringBuilder(w);
                for (int x = min.getX(); x <= max.getX(); x++) {
                    m.set(x, y, z);
                    if (!l.isLoaded(m)) {
                        row.append('?');
                        continue;
                    }
                    BlockState st = l.getBlockState(m);
                    if (st.isAir() || !pred.test(st)) {
                        row.append(st.getFluidState().isEmpty() ? '.' : '~');
                        continue;
                    }
                    String id = Ser.id(st);
                    Character ch = legend.get(id);
                    if (ch == null) {
                        ch = legend.size() < symbols.length() ? symbols.charAt(legend.size()) : '!';
                        legend.put(id, ch);
                    }
                    row.append(ch);
                    any = true;
                }
                rows.add(row.toString());
            }
            if (any) layers.add("y=" + y, rows);
        }
        JsonObject leg = new JsonObject();
        legend.forEach((id, ch) -> leg.addProperty(String.valueOf(ch), id));
        leg.addProperty(".", "air/filtered");
        leg.addProperty("~", "fluid");
        leg.addProperty("?", "unloaded");
        if (legend.size() > symbols.length()) leg.addProperty("!", "other (too many block types)");
        out.add("legend", leg);
        out.addProperty("orientation", "each layer: rows = z from " + min.getZ() + " (north) to " + max.getZ()
                + ", columns = x from " + min.getX() + " (west) to " + max.getX());
        out.add("layers", layers);
    }

    static JsonObject summary(Ctx c) {
        Actor actor = c.actor();
        Level l = actor.level();
        BlockPos center = actor.player().blockPosition();
        int r = c.p().integer("radius", 16, 4, 48);
        int v = c.p().integer("vertical", 8, 2, 64);
        BlockPos min = center.offset(-r, -v, -r), max = center.offset(r, v, r);

        JsonObject o = new JsonObject();
        JsonObject env = new JsonObject();
        env.addProperty("dimension", l.dimension().location().toString());
        l.getBiome(center).unwrapKey().ifPresent(k -> env.addProperty("biome", k.location().toString()));
        env.addProperty("time_of_day", l.getDayTime() % 24000L);
        env.addProperty("raining", l.isRaining());
        env.addProperty("light", light(l, center));
        env.addProperty("can_see_sky", l.canSeeSky(center));
        o.add("environment", env);
        o.add("center", Ser.pos(center));

        Map<String, Integer> counts = new HashMap<>();
        BlockScan.Result res = BlockScan.scan(l, min, max, null, (p, st) -> {
            if (!st.isAir()) counts.merge(Ser.id(st), 1, Integer::sum);
            return true;
        });
        o.add("common_blocks", sortedCounts(counts, 25));
        if (res.unloadedChunks() > 0) o.addProperty("unloaded_chunks", res.unloadedChunks());

        // Block entities are where the interesting stuff is (machines, storage, pipes ...).
        record BE(String id, BlockPos pos, double d2) {}
        List<BE> bes = new ArrayList<>();
        for (int cx = SectionPos.blockToSectionCoord(min.getX()); cx <= SectionPos.blockToSectionCoord(max.getX()); cx++) {
            for (int cz = SectionPos.blockToSectionCoord(min.getZ()); cz <= SectionPos.blockToSectionCoord(max.getZ()); cz++) {
                LevelChunk ch = l.getChunkSource().getChunkNow(cx, cz);
                if (ch == null) continue;
                for (Map.Entry<BlockPos, BlockEntity> e : ch.getBlockEntities().entrySet()) {
                    BlockPos p = e.getKey();
                    if (p.getX() < min.getX() || p.getX() > max.getX() || p.getY() < min.getY() || p.getY() > max.getY()
                            || p.getZ() < min.getZ() || p.getZ() > max.getZ()) continue;
                    bes.add(new BE(Ser.id(l.getBlockState(p)), p, p.distSqr(center)));
                }
            }
        }
        bes.sort(Comparator.comparingDouble(BE::d2));
        JsonArray beArr = new JsonArray();
        Map<String, Integer> beCounts = new HashMap<>();
        for (BE b : bes) beCounts.merge(b.id, 1, Integer::sum);
        for (BE b : bes.subList(0, Math.min(40, bes.size()))) {
            JsonObject e = new JsonObject();
            e.addProperty("id", b.id);
            e.add("pos", Ser.pos(b.pos));
            e.addProperty("distance", Ser.round(Math.sqrt(b.d2)));
            beArr.add(e);
        }
        o.add("block_entities", beArr);
        if (bes.size() > 40) o.add("block_entity_counts", sortedCounts(beCounts, 40));

        Vec3 eye = actor.player().position();
        List<Entity> ents = l.getEntities(actor.player(), new AABB(min.getCenter(), max.getCenter()).inflate(1));
        ents.sort(Comparator.comparingDouble(e -> e.distanceToSqr(eye)));
        JsonArray ea = new JsonArray();
        for (Entity e : ents.subList(0, Math.min(20, ents.size()))) ea.add(Ser.entity(e, eye));
        o.add("entities", ea);
        if (ents.size() > 20) o.addProperty("entities_total", ents.size());
        return o;
    }

    static JsonObject entities(Ctx c) {
        Level l = c.level();
        Vec3 center;
        if (c.p().has("center")) {
            double[] v = c.p().vec("center");
            center = new Vec3(v[0], v[1], v[2]);
        } else {
            center = c.actor().player().position();
        }
        double r = Math.min(128, c.p().number("radius", 24));
        int limit = c.p().integer("limit", 30, 1, 200);
        List<String> types = c.p().strings("types");
        Actor self = c.actorOrNull();
        List<Entity> ents = l.getEntities(self == null ? null : self.player(), new AABB(center, center).inflate(r),
                e -> e.position().distanceTo(center) <= r && matchesType(e, types));
        ents.sort(Comparator.comparingDouble(e -> e.distanceToSqr(center)));
        JsonArray out = new JsonArray();
        for (Entity e : ents.subList(0, Math.min(limit, ents.size()))) out.add(Ser.entity(e, center));
        return Json.obj("entities", out, "total", ents.size());
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private static boolean matchesType(Entity e, List<String> types) {
        if (types.isEmpty()) return true;
        String id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
        for (String t : types) if (id.equals(t) || id.contains(t.replace("*", ""))) return true;
        return false;
    }

    static JsonObject sortedCounts(Map<String, Integer> counts, int limit) {
        JsonObject o = new JsonObject();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(limit)
                .forEach(e -> o.addProperty(e.getKey(), e.getValue()));
        return o;
    }

    private static void addScanInfo(JsonObject out, BlockScan.Result res) {
        if (res.unloadedChunks() > 0) out.addProperty("unloaded_chunks_skipped", res.unloadedChunks());
        if (res.stoppedEarly()) out.addProperty("truncated", true);
    }

    public static BlockPos pos(Ctx c, String name) {
        int[] p = c.p().ipos(name);
        return new BlockPos(p[0], p[1], p[2]);
    }

    public static void requireLoaded(Level l, BlockPos pos) {
        if (!l.isLoaded(pos)) {
            throw RpcException.failed("not_loaded", "chunk at " + pos.toShortString() + " is not loaded (right after joining a "
                    + "world, chunks arrive over a few seconds: try again)");
        }
    }

    /** A position an action works on: it must be in a loaded chunk, or an unloaded chunk would read as air. */
    public static BlockPos actionPos(Ctx c, String name) {
        BlockPos pos = pos(c, name);
        requireLoaded(c.actor().level(), pos);
        return pos;
    }
}

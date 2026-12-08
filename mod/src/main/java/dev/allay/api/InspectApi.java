package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

/**
 * Server-authoritative inspection through NeoForge capabilities and saved NBT: works for any mod's machines,
 * pipes and storage without mod-specific code. Needs the server (dedicated bridge, singleplayer or the tunnel).
 */
public final class InspectApi {
    private InspectApi() {}

    static final Direction[] SIDES_AND_NULL = {null, Direction.UP, Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("world.inspect")
                .need(RpcMethod.Need.SERVER)
                .desc("Deep, server-side look at one block: its items (any inventory), fluid tanks, energy buffer, which "
                        + "other capabilities it exposes, and optionally its saved NBT (machine state, configuration, progress). "
                        + "Works for modded machines without opening their GUI. AE2 cable buses list their parts by face "
                        + "(ae2_parts).")
                .params(Schema.object()
                        .req("pos", Schema.pos(), "Block position")
                        .opt("side", Schema.enumOf("up", "down", "north", "south", "west", "east"), "Query capabilities from this side only")
                        .opt("nbt", Schema.bool(false), "Include the block entity's saved NBT (can be long)")
                        .opt("max_nbt_chars", Schema.integer(200, 20000, 4000), "Truncate NBT after this many characters"))
                .handler(InspectApi::inspect));

        r.register(RpcMethod.<Ctx>builder("world.containers")
                .need(RpcMethod.Need.SERVER)
                .desc("Find inventories near a point (chests, machines, drawers, tanks ...) and summarise their contents, "
                        + "e.g. to locate stored materials. Optional item filter (id, #tag, substring).")
                .params(Schema.object()
                        .opt("center", Schema.pos(), "Center (default: actor position)")
                        .opt("radius", Schema.integer(1, 48, 16), "Radius")
                        .opt("item", Schema.str(), "Only containers holding this item")
                        .opt("limit", Schema.integer(1, 100, 30), "Max containers"))
                .handler(InspectApi::containers));

        r.register(RpcMethod.<Ctx>builder("entity.inspect")
                .need(RpcMethod.Need.SERVER)
                .desc("Server-side details of an entity (by eid): saved NBT (health, owner, AI state, mod data attachments) "
                        + "and its inventory if it has one (minecart chests, villagers' trades are in NBT).")
                .params(Schema.object()
                        .req("eid", Schema.integer(), "Entity id from world_entities")
                        .opt("max_nbt_chars", Schema.integer(200, 20000, 3000), "Truncate NBT after this many characters"))
                .handler(InspectApi::inspectEntity));
    }

    static Object inspect(Ctx c) {
        ServerLevel level = c.serverLevel();
        BlockPos pos = WorldApi.pos(c, "pos");
        WorldApi.requireLoaded(level, pos);
        BlockState state = level.getBlockState(pos);
        BlockEntity be = level.getBlockEntity(pos);
        JsonObject o = new JsonObject();
        o.add("pos", Ser.pos(pos));
        o.add("block", Ser.block(state, true));
        if (be != null) o.addProperty("block_entity", BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType()).toString());

        Direction[] sides = c.p().has("side") ? new Direction[] {Direction.byName(c.p().str("side"))} : SIDES_AND_NULL;
        JsonObject items = itemCap(level, pos, state, be, sides, c);
        if (items != null) o.add("items", items);
        JsonObject fluids = fluidCap(level, pos, state, be, sides);
        if (fluids != null) o.add("fluids", fluids);
        JsonObject energy = energyCap(level, pos, state, be, sides);
        if (energy != null) o.add("energy", energy);
        if (be != null && net.neoforged.fml.ModList.get().isLoaded("ae2")) {
            JsonObject parts = dev.allay.integration.ae2.Ae2Parts.parts(be);
            if (parts != null) {
                o.add("ae2_parts", parts);
                o.addProperty("ae2_parts_note", "Click a part by its face: action_use_block with face=<side>.");
            }
        }
        List<String> other = otherCaps(level, pos, state, be);
        if (!other.isEmpty()) o.add("other_capabilities", Json.strings(other));

        var adapter = dev.allay.adapters.Adapters.forBlock(Ser.id(state));
        CompoundTag tag = be != null && (c.p().bool("nbt", false) || adapter != null) ? be.saveWithFullMetadata(level.registryAccess()) : null;
        if (adapter != null) {
            JsonObject a = Json.obj("id", adapter.id());
            if (!adapter.notes().isEmpty()) a.addProperty("notes", adapter.notes());
            if (tag != null) {
                JsonObject fields = dev.allay.adapters.Adapters.nbtFields(adapter, tag);
                if (!fields.isEmpty()) a.add("values", fields);
            }
            o.add("adapter", a);
        }
        if (c.p().bool("nbt", false) && tag != null) {
            o.add("nbt", Ser.nbt(tag, c.p().integer("max_nbt_chars", 4000, 200, 20000)));
        }
        return o;
    }

    private static String sideName(@Nullable Direction d) {
        return d == null ? "any" : d.getName();
    }

    /** Finds the first side exposing a capability, and lists all sides that do. */
    static <T> @Nullable Map.Entry<T, List<String>> query(net.minecraft.world.level.Level l, BlockPos pos, BlockState st, @Nullable BlockEntity be,
                                                                  BlockCapability<T, @Nullable Direction> cap, Direction[] sides) {
        T first = null;
        List<String> found = new ArrayList<>();
        for (Direction d : sides) {
            T h;
            try {
                h = l.getCapability(cap, pos, st, be, d);
            } catch (RuntimeException e) {
                continue; // a misbehaving provider must not break inspection
            }
            if (h != null) {
                if (first == null) first = h;
                found.add(sideName(d));
            }
        }
        return first == null ? null : Map.entry(first, found);
    }

    private static @Nullable JsonObject itemCap(ServerLevel l, BlockPos pos, BlockState st, @Nullable BlockEntity be, Direction[] sides, Ctx c) {
        var e = query(l, pos, st, be, Capabilities.ItemHandler.BLOCK, sides);
        if (e == null) return null;
        IItemHandler h = e.getKey();
        JsonObject o = new JsonObject();
        o.addProperty("slots", h.getSlots());
        JsonArray arr = new JsonArray();
        int empty = 0;
        for (int i = 0; i < h.getSlots() && i < 512; i++) {
            ItemStack s = h.getStackInSlot(i);
            if (s.isEmpty()) {
                empty++;
                continue;
            }
            if (arr.size() >= 64) continue;
            JsonObject so = Ser.item(s, false, l.registryAccess());
            so.addProperty("slot", i);
            int lim = h.getSlotLimit(i);
            if (lim != 64 && lim != s.getMaxStackSize()) so.addProperty("slot_limit", lim);
            arr.add(so);
        }
        o.add("stacks", arr);
        o.addProperty("empty_slots", empty);
        o.add("sides", Json.strings(e.getValue()));
        return o;
    }

    static @Nullable JsonObject fluidCap(net.minecraft.world.level.Level l, BlockPos pos, BlockState st, @Nullable BlockEntity be, Direction[] sides) {
        var e = query(l, pos, st, be, Capabilities.FluidHandler.BLOCK, sides);
        if (e == null) return null;
        IFluidHandler h = e.getKey();
        JsonArray tanks = new JsonArray();
        for (int i = 0; i < h.getTanks() && i < 32; i++) {
            FluidStack f = h.getFluidInTank(i);
            JsonObject t = new JsonObject();
            t.addProperty("tank", i);
            if (!f.isEmpty()) {
                t.addProperty("fluid", BuiltInRegistries.FLUID.getKey(f.getFluid()).toString());
                t.addProperty("amount_mb", f.getAmount());
            }
            t.addProperty("capacity_mb", h.getTankCapacity(i));
            tanks.add(t);
        }
        return Json.obj("tanks", tanks, "sides", Json.strings(e.getValue()));
    }

    static @Nullable JsonObject energyCap(net.minecraft.world.level.Level l, BlockPos pos, BlockState st, @Nullable BlockEntity be, Direction[] sides) {
        var e = query(l, pos, st, be, Capabilities.EnergyStorage.BLOCK, sides);
        if (e == null) return null;
        IEnergyStorage h = e.getKey();
        JsonObject o = Json.obj("stored_fe", h.getEnergyStored(), "capacity_fe", h.getMaxEnergyStored());
        o.addProperty("can_insert", h.canReceive());
        o.addProperty("can_extract", h.canExtract());
        o.add("sides", Json.strings(e.getValue()));
        return o;
    }

    /** Every other registered block capability this block answers to (names only): hints at mod-specific APIs. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<String> otherCaps(ServerLevel l, BlockPos pos, BlockState st, @Nullable BlockEntity be) {
        List<String> out = new ArrayList<>();
        for (BlockCapability<?, ?> cap : BlockCapability.getAll()) {
            if (cap == Capabilities.ItemHandler.BLOCK || cap == Capabilities.FluidHandler.BLOCK || cap == Capabilities.EnergyStorage.BLOCK) continue;
            try {
                Object h = null;
                if (cap.contextClass() == Direction.class) {
                    for (Direction d : SIDES_AND_NULL) {
                        h = l.getCapability((BlockCapability) cap, pos, st, be, d);
                        if (h != null) break;
                    }
                } else if (cap.contextClass() == Void.class) {
                    h = l.getCapability((BlockCapability) cap, pos, st, be, null);
                } else {
                    continue; // unknown context type: can't build one generically
                }
                if (h != null) out.add(cap.name().toString());
            } catch (RuntimeException ignored) {
                // some providers reject a null context
            }
        }
        return out;
    }

    static Object containers(Ctx c) {
        ServerLevel level = c.serverLevel();
        BlockPos center;
        if (c.p().has("center")) center = WorldApi.pos(c, "center");
        else if (c.actorOrNull() != null) center = c.actor().player().blockPosition();
        else throw RpcException.invalidParams("give center (no actor)");
        int radius = c.p().integer("radius", 16, 1, 48);
        int limit = c.p().integer("limit", 30, 1, 100);
        var filter = c.p().has("item") ? Lookup.items(List.of(c.p().str("item"))) : null;

        record Hit(BlockPos pos, double dist, JsonObject json) {}
        List<Hit> hits = new ArrayList<>();
        int cx0 = (center.getX() - radius) >> 4, cx1 = (center.getX() + radius) >> 4;
        int cz0 = (center.getZ() - radius) >> 4, cz1 = (center.getZ() + radius) >> 4;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue; // never load chunks
                for (var entry : chunk.getBlockEntities().entrySet()) {
                    BlockPos p = entry.getKey();
                    if (p.distManhattan(center) > radius * 3 || p.distSqr(center) > (double) radius * radius) continue;
                    BlockEntity be = entry.getValue();
                    IItemHandler h;
                    try {
                        h = level.getCapability(Capabilities.ItemHandler.BLOCK, p, be.getBlockState(), be, null);
                    } catch (RuntimeException e) {
                        continue;
                    }
                    if (h == null) continue;
                    Map<String, Integer> totals = new TreeMap<>();
                    int used = 0;
                    boolean match = filter == null;
                    for (int i = 0; i < h.getSlots() && i < 2048; i++) {
                        ItemStack s = h.getStackInSlot(i);
                        if (s.isEmpty()) continue;
                        used++;
                        if (filter != null && filter.test(s)) match = true;
                        totals.merge(BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), s.getCount(), Integer::sum);
                    }
                    if (!match) continue;
                    JsonObject o = new JsonObject();
                    o.add("pos", Ser.pos(p));
                    o.addProperty("block", Ser.id(be.getBlockState()));
                    o.addProperty("slots", h.getSlots());
                    o.addProperty("used_slots", used);
                    Map<String, Integer> top = new LinkedHashMap<>();
                    totals.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(12)
                            .forEach(en -> top.put(en.getKey(), en.getValue()));
                    o.add("items", Json.toTree(top));
                    if (totals.size() > 12) o.addProperty("more_item_types", totals.size() - 12);
                    hits.add(new Hit(p, p.distSqr(center), o));
                }
            }
        }
        hits.sort((a, b) -> Double.compare(a.dist, b.dist));
        JsonArray arr = new JsonArray();
        for (int i = 0; i < hits.size() && i < limit; i++) arr.add(hits.get(i).json);
        return Json.obj("containers", arr, "total", hits.size());
    }

    static Object inspectEntity(Ctx c) {
        ServerLevel level = c.serverLevel();
        Entity e = level.getEntity(c.p().integer("eid"));
        if (e == null) throw RpcException.failed("no_entity", "no entity with that id in this dimension");
        JsonObject o = Ser.entity(e, null);
        CompoundTag tag = e.saveWithoutId(new CompoundTag());
        o.add("nbt", Ser.nbt(tag, c.p().integer("max_nbt_chars", 3000, 200, 20000)));
        IItemHandler h = e.getCapability(Capabilities.ItemHandler.ENTITY, null);
        if (h != null) {
            JsonArray arr = new JsonArray();
            for (int i = 0; i < h.getSlots() && arr.size() < 64; i++) {
                ItemStack s = h.getStackInSlot(i);
                if (s.isEmpty()) continue;
                JsonObject so = Ser.item(s, false, level.registryAccess());
                so.addProperty("slot", i);
                arr.add(so);
            }
            o.add("items", arr);
        }
        return o;
    }
}

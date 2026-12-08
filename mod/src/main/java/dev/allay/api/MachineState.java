package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import net.minecraft.core.Direction;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.BlockCapability;
import org.jetbrains.annotations.Nullable;

/**
 * What a machine's screen shows besides slots: energy, fluid and chemical tanks, progress. Many mods (Mekanism among them)
 * sync these into the client's copy of the block entity while the screen is open, not through ContainerData, so they are
 * read from the block entity behind the menu, with the same capabilities world_inspect uses. Main thread only.
 */
public final class MachineState {
    private MachineState() {}

    /** The block entity a menu belongs to: a no-argument getter or a field of a BlockEntity type. Null if none. */
    static @Nullable BlockEntity blockEntity(AbstractContainerMenu menu) {
        for (Class<?> c = menu.getClass(); c != null && c != AbstractContainerMenu.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers()) || !BlockEntity.class.isAssignableFrom(m.getReturnType())) continue;
                try {
                    m.setAccessible(true);
                    if (m.invoke(menu) instanceof BlockEntity be) return be;
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // try the next one
                }
            }
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !BlockEntity.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    if (f.get(menu) instanceof BlockEntity be) return be;
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // try the next one
                }
            }
        }
        return null;
    }

    /** Energy, fluids, chemicals and progress of the open menu's machine; null when there is nothing to tell. */
    public static @Nullable JsonObject describe(AbstractContainerMenu menu, Level level) {
        JsonObject o = new JsonObject();
        BlockEntity be = blockEntity(menu);
        if (be != null && be.getLevel() == level) fromBlockEntity(o, be, level);
        fromMenuFields(o, menu);
        return o.isEmpty() ? null : o;
    }

    /**
     * Tanks and energy buffers the menu holds itself (IE's coke oven menu has the synced FluidTank as a field): used for
     * what the block entity did not give.
     */
    private static void fromMenuFields(JsonObject o, AbstractContainerMenu menu) {
        java.util.List<net.neoforged.neoforge.fluids.capability.IFluidHandler> fluids = new java.util.ArrayList<>();
        net.neoforged.neoforge.energy.IEnergyStorage energy = null;
        for (Class<?> c = menu.getClass(); c != null && c != AbstractContainerMenu.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Object v;
                try {
                    f.setAccessible(true);
                    v = f.get(menu);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    continue;
                }
                java.util.List<Object> vals = new java.util.ArrayList<>();
                if (v instanceof java.util.Collection<?> col) vals.addAll(col);
                else if (v instanceof Object[] arr) vals.addAll(java.util.Arrays.asList(arr));
                else vals.add(v);
                for (Object x : vals) {
                    if (x instanceof net.neoforged.neoforge.fluids.capability.IFluidHandler h && fluids.size() < 8) fluids.add(h);
                    else if (x instanceof net.neoforged.neoforge.energy.IEnergyStorage es && energy == null) energy = es;
                }
            }
        }
        if (!o.has("fluid_tanks") && !fluids.isEmpty()) {
            JsonArray tanks = new JsonArray();
            for (var h : fluids) {
                for (int i = 0; i < h.getTanks() && tanks.size() < 16; i++) {
                    var f = h.getFluidInTank(i);
                    JsonObject t = new JsonObject();
                    t.addProperty("tank", tanks.size());
                    if (!f.isEmpty()) {
                        t.addProperty("fluid", net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(f.getFluid()).toString());
                        t.addProperty("amount_mb", f.getAmount());
                    }
                    t.addProperty("capacity_mb", h.getTankCapacity(i));
                    tanks.add(t);
                }
            }
            o.add("fluid_tanks", tanks);
        }
        if (!o.has("energy") && energy != null) {
            o.add("energy", dev.allay.bridge.Json.obj("stored_fe", energy.getEnergyStored(), "capacity_fe", energy.getMaxEnergyStored()));
        }
    }

    private static void fromBlockEntity(JsonObject o, BlockEntity be, Level level) {
        var pos = be.getBlockPos();
        var st = be.getBlockState();
        try {
            JsonObject energy = InspectApi.energyCap(level, pos, st, be, InspectApi.SIDES_AND_NULL);
            if (energy != null) {
                energy.remove("sides");
                o.add("energy", energy);
            }
            JsonObject fluids = InspectApi.fluidCap(level, pos, st, be, InspectApi.SIDES_AND_NULL);
            if (fluids != null) o.add("fluid_tanks", fluids.get("tanks"));
            JsonArray chem = chemicals(level, be);
            if (chem != null) o.add("chemical_tanks", chem);
        } catch (RuntimeException ignored) {
            // a provider that only works server-side
        }
        Double progress = progress(be);
        if (progress != null) o.addProperty("progress", Math.round(progress * 1000) / 1000.0);
    }

    /** Mekanism-style progress, 0..1: a public getScaledProgress() on the block entity. */
    private static @Nullable Double progress(BlockEntity be) {
        try {
            Method m = be.getClass().getMethod("getScaledProgress");
            if (m.getParameterCount() == 0 && (m.getReturnType() == double.class || m.getReturnType() == float.class)) {
                return ((Number) m.invoke(be)).doubleValue();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // no such method
        }
        return null;
    }

    /**
     * Chemical tanks (Mekanism's chemical handler, by reflection on its API: getChemicalTanks, getChemicalInTank,
     * getChemicalTankCapacity, ChemicalStack.getTypeRegistryName/getAmount).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static @Nullable JsonArray chemicals(Level level, BlockEntity be) {
        for (BlockCapability<?, ?> cap : BlockCapability.getAll()) {
            if (!cap.name().toString().equals("mekanism:chemical_handler") || cap.contextClass() != Direction.class) continue;
            Object h = null;
            for (Direction d : InspectApi.SIDES_AND_NULL) {
                try {
                    h = level.getCapability((BlockCapability) cap, be.getBlockPos(), be.getBlockState(), be, d);
                } catch (RuntimeException ignored) {
                    // next side
                }
                if (h != null) break;
            }
            if (h == null) return null;
            try {
                // Through the API interface: the handler's own class may not be public.
                Class<?> api = dev.allay.integration.Reflect.cls("mekanism.api.chemical.IChemicalHandler");
                int n = ((Number) api.getMethod("getChemicalTanks").invoke(h)).intValue();
                JsonArray tanks = new JsonArray();
                for (int i = 0; i < n && i < 16; i++) {
                    Object stack = api.getMethod("getChemicalInTank", int.class).invoke(h, i);
                    JsonObject t = new JsonObject();
                    t.addProperty("tank", i);
                    long amount = ((Number) stack.getClass().getMethod("getAmount").invoke(stack)).longValue();
                    if (amount > 0) {
                        t.addProperty("chemical", String.valueOf(stack.getClass().getMethod("getTypeRegistryName").invoke(stack)));
                        t.addProperty("amount_mb", amount);
                    }
                    t.addProperty("capacity_mb", ((Number) api.getMethod("getChemicalTankCapacity", int.class).invoke(h, i)).longValue());
                    tanks.add(t);
                }
                return tanks;
            } catch (ReflectiveOperationException | RuntimeException e) {
                return null;
            }
        }
        return null;
    }
}

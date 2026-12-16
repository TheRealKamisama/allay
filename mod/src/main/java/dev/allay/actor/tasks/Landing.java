package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.api.Ser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * Where someone standing on a block ends up once that block is gone.
 *
 * @param blocks how far the feet fall (1: onto the next block of a shaft)
 * @param fluid  the fluid fallen into, or null
 * @param known  false when the column runs out of the world or into terrain that is not loaded
 */
record Landing(int blocks, @Nullable String fluid, boolean lava, boolean known) {
    static Landing below(Level level, BlockPos floor) {
        int n = 1;
        for (BlockPos p = floor.below(); ; p = p.below(), n++) {
            if (!level.isLoaded(p) || p.getY() < level.getMinBuildHeight()) return new Landing(n, null, false, false);
            var st = level.getBlockState(p);
            var f = st.getFluidState();
            if (!f.isEmpty()) {
                return new Landing(n, BuiltInRegistries.FLUID.getKey(f.getType()).toString(), f.is(net.minecraft.tags.FluidTags.LAVA), true);
            }
            if (!st.getCollisionShape(level, p).isEmpty()) return new Landing(n, null, false, true);
        }
    }

    String text() {
        return blocks + (blocks == 1 ? " block" : " blocks") + (fluid != null ? " into " + fluid : "")
                + (known ? "" : " or more (nothing under it that is loaded)");
    }

    void describe(JsonObject o) {
        o.addProperty("fall", blocks);
        if (fluid != null) o.addProperty("into", fluid);
        if (!known) o.addProperty("fall_unknown", true);
    }
}

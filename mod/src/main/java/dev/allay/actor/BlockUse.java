package dev.allay.actor;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;

/** What a right-click would do, judged without clicking: from which hooks the block's or item's class overrides. */
public final class BlockUse {
    private BlockUse() {}

    private static final ClassValue<Boolean> REACTS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null && c != BlockBehaviour.class; c = c.getSuperclass()) {
                try {
                    for (var m : c.getDeclaredMethods()) {
                        if (m.getName().equals("useWithoutItem") || m.getName().equals("useItemOn")) return true;
                    }
                } catch (LinkageError e) {
                    return true; // refers to a class of a mod that is not installed: assume it reacts
                }
            }
            return false;
        }
    };

    private static final ClassValue<Boolean> FIRST = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                for (var m : type.getMethods()) {
                    if (m.getName().equals("onItemUseFirst")) return !m.getDeclaringClass().isInterface();
                }
            } catch (LinkageError e) {
                return true;
            }
            return false;
        }
    };

    /** Whether the block does something of its own when right-clicked (opens a GUI, flips, takes an item). */
    public static boolean reacts(Level level, BlockPos pos) {
        BlockState s = level.getBlockState(pos);
        return level.getBlockEntity(pos) != null || REACTS.get(s.getBlock().getClass());
    }

    /** Whether right-clicking the block opens a menu, as far as the block says so. */
    public static boolean opensMenu(Level level, BlockPos pos) {
        try {
            return level.getBlockState(pos).getMenuProvider(level, pos) != null;
        } catch (RuntimeException e) {
            return false; // a modded block that expects to be asked on the server only
        }
    }

    /**
     * Whether a click with this stack goes to the block like a bare hand's would: not a tool that acts before the block
     * (wrenches, network tools), nothing that holds fluid, and no block that would be placed instead.
     */
    public static boolean likeEmptyHand(ItemStack st, boolean blockOpensMenu) {
        return !st.isDamageableItem() && !FIRST.get(st.getItem().getClass()) && !holdsFluid(st)
                && (blockOpensMenu || !(st.getItem() instanceof BlockItem));
    }

    public static boolean holdsFluid(ItemStack st) {
        return st.getItem() instanceof net.minecraft.world.item.BucketItem
                || net.neoforged.neoforge.fluids.FluidUtil.getFluidHandler(st).isPresent();
    }
}

package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.api.MenuInfo;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Right-clicks a block (open a machine/chest, flip a lever, use an item on it) and reports any menu that opens. */
public final class UseBlockTask implements TaskRunner.Task {
    private final Actor a;
    private final BlockPos pos;
    private final @Nullable Direction face;
    /** Pass as the item to click with an empty hand. */
    public static final Predicate<ItemStack> EMPTY_HAND = ItemStack::isEmpty;

    private final @Nullable Predicate<ItemStack> item;
    private String heldId = "empty";
    private final boolean sneak;
    private final boolean approach;
    private @Nullable MoveTask move;
    private int step;
    private int usedAt;
    private @Nullable AbstractContainerMenu menuBefore;
    private InteractionResult result = InteractionResult.PASS;
    private java.util.Map<String, Integer> countsBefore = java.util.Map.of(), lastCounts = java.util.Map.of(), fluidsBefore = java.util.Map.of();
    private int changedAt;
    private boolean heldFluid;

    /** mB of each fluid held in the inventory's containers (buckets, tanks, cells). */
    static java.util.Map<String, Integer> fluids(Player p) {
        java.util.Map<String, Integer> m = new java.util.HashMap<>();
        for (ItemStack st : p.getInventory().items) {
            if (st.isEmpty()) continue;
            net.neoforged.neoforge.fluids.FluidUtil.getFluidContained(st).ifPresent(f -> m.merge(
                    net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(f.getFluid()).toString(), f.getAmount() * st.getCount(), Integer::sum));
        }
        return m;
    }

    public UseBlockTask(Actor a, BlockPos pos, @Nullable Direction face, @Nullable Predicate<ItemStack> item, boolean sneak, boolean approach) {
        this.a = a;
        this.pos = pos.immutable();
        this.face = face;
        this.item = item;
        this.sneak = sneak;
        this.approach = approach;
    }

    @Override
    public String name() {
        return "use_block";
    }

    @Override
    public @Nullable Object tick(int tick) {
        Player p = a.player();
        switch (step) {
            case 0 -> {
                if (!MineTask.inReach(p, pos)) {
                    if (!approach) throw RpcException.failed("out_of_reach", "block is out of reach");
                    if (move == null) move = MoveTask.reach(a, pos);
                    if (move.tick(tick) == null) return null;
                }
                if (item == EMPTY_HAND) {
                    if (!Inv.emptyHand(a)) throw RpcException.failed("inventory_full", "no free slot to empty the hand into");
                } else if (item != null && !item.test(p.getMainHandItem())) {
                    int slot = Inv.find(p, item);
                    if (slot < 0) throw RpcException.failed("missing_item", "the item to use is not in the inventory");
                    Inv.toHand(a, slot);
                }
                if (p.containerMenu != p.inventoryMenu) a.closeMenu();
                if (sneak) a.move(0, 0, false, true, false);
                step = 1;
                return null;
            }
            case 1 -> {
                Vec3 eye = p.getEyePosition();
                Direction f = face != null ? face
                        : Direction.getNearest(eye.x - (pos.getX() + 0.5), eye.y - (pos.getY() + 0.5), eye.z - (pos.getZ() + 0.5));
                Vec3 loc = Vec3.atCenterOf(pos).add(Vec3.atLowerCornerOf(f.getNormal()).scale(0.5));
                a.lookAt(loc);
                menuBefore = p.containerMenu;
                countsBefore = Inv.counts(p);
                fluidsBefore = fluids(p);
                heldFluid = net.neoforged.neoforge.fluids.FluidUtil.getFluidHandler(p.getMainHandItem()).isPresent();
                heldId = p.getMainHandItem().isEmpty() ? "empty" : Ser.id(p.getMainHandItem());
                result = a.useItemOn(InteractionHand.MAIN_HAND, new BlockHitResult(loc, f, pos, false));
                if (sneak) a.stopMoving();
                usedAt = tick;
                step = 2;
                return null;
            }
            default -> {
                boolean opened = p.containerMenu != menuBefore && p.containerMenu != p.inventoryMenu;
                // A lagging server answers late (a bucket emptied into a machine): report once the inventory settles.
                java.util.Map<String, Integer> now = Inv.counts(p);
                if (!now.equals(lastCounts)) {
                    lastCounts = now;
                    changedAt = tick;
                }
                boolean settled = !now.equals(countsBefore) ? tick - changedAt >= 3 : tick - usedAt > (heldFluid ? 40 : 10);
                if (opened || (tick - usedAt > 10 && settled) || tick - usedAt > 100) {
                    JsonObject o = new JsonObject();
                    JsonObject change = Inv.diff(countsBefore, now);
                    if (change.size() > 0) o.add("inventory_change", change);
                    JsonObject fl = Inv.diff(fluidsBefore, fluids(p));
                    if (fl.size() > 0) {
                        o.add("fluid_change", fl);
                    } else if (heldFluid && !opened) {
                        o.addProperty("note", "no fluid moved: this block does not take or give fluid through a held container "
                                + "on this face (try other faces, or pipes), or it is full/empty");
                    }
                    o.addProperty("result", result.toString().toLowerCase());
                    o.add("block", Ser.block(a.level().getBlockState(pos), true));
                    // Wrenches, network tools and the like answer the click themselves: say what was in hand.
                    o.addProperty("held", heldId);
                    if (opened) o.add("menu", MenuInfo.describe(p, false));
                    return o;
                }
                return null;
            }
        }
    }

    @Override
    public void onStop() {
        a.stopMoving();
        if (move != null) move.onStop();
    }
}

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
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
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
                    if (!approach) throw RpcException.failed("out_of_reach", "block is out of reach; move closer or pass approach=true");
                    if (move == null) move = MoveTask.reach(a, pos);
                    if (move.tick(tick) == null) return null;
                } else if (move != null) {
                    a.stopMoving(); // in reach before the walk was over: let go of its keys
                    move = null;
                }
                if (a.level().getBlockState(pos).isAir()) {
                    // Nobody can click a block they do not see yet, and a server opening a machine the client has not
                    // received makes some mods drop the connection: give a fresh block a moment to arrive.
                    if (unseenSince < 0) unseenSince = tick;
                    if (a.isClientSide() && tick - unseenSince < 10 + a.serverAnswerTicks()) return null;
                    if (item == null || item == EMPTY_HAND) {
                        throw RpcException.failed("no_block", "there is no block at " + pos.toShortString() + " to use");
                    }
                }
                if (item == EMPTY_HAND) {
                    if (!Inv.emptyHand(a)) standIn(p);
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
                ItemStack held = p.getMainHandItem();
                boolean bucket = held.getItem() instanceof BucketItem;
                menuBefore = p.containerMenu;
                countsBefore = Inv.counts(p);
                fluidsBefore = fluids(p);
                heldFluid = dev.allay.actor.BlockUse.holdsFluid(held);
                heldId = held.isEmpty() ? "empty" : Ser.id(held);
                boolean named = item != null && item != EMPTY_HAND && held.getUseDuration(p) == 0;
                result = a.useItemOn(InteractionHand.MAIN_HAND, new BlockHitResult(loc, f, pos, false));
                // Like the game's own right-click: when neither the block nor the item did anything with the block, the item
                // is used by itself. That is how a bucket scoops up a source or pours, along the line of sight.
                if (result == InteractionResult.PASS && (heldFluid || named)) {
                    if (bucket) aimBucket(p, loc);
                    result = a.useItem(InteractionHand.MAIN_HAND);
                    usedInAir = true;
                }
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
                        o.addProperty("note", usedInAir ? "no fluid moved: an empty bucket needs a source block (level 0, not flowing) "
                                + "in sight, a full one a face with free space in front of it, and the spot may be protected"
                                : "no fluid moved: this block does not take or give fluid through a held container "
                                + "on this face (try other faces, or pipes), or it is full/empty");
                    }
                    o.addProperty("result", result.toString().toLowerCase());
                    o.add("block", Ser.block(a.level().getBlockState(pos), true));
                    // Wrenches, network tools and the like answer the click themselves: say what was in hand.
                    o.addProperty("held", heldId);
                    if (standIn) o.addProperty("hand_note", "every slot is full, so the click was made holding " + heldId + " (it does "
                            + "not change what the block does); drop or store a stack for a bare hand");
                    if (opened) o.add("menu", MenuInfo.describe(p, false));
                    return o;
                }
                return null;
            }
        }
    }

    private int unseenSince = -1;
    private boolean usedInAir;
    private boolean standIn;

    /** No room to empty the hand: click with a stack that leaves the click to the block, as any player would. */
    private void standIn(Player p) {
        boolean menu = dev.allay.actor.BlockUse.opensMenu(a.level(), pos);
        Predicate<ItemStack> ok = st -> !st.isEmpty() && dev.allay.actor.BlockUse.likeEmptyHand(st, menu);
        int slot = Inv.find(p, ok);
        if (slot < 0) {
            JsonObject d = new JsonObject();
            d.addProperty("held", Ser.id(p.getMainHandItem()));
            throw RpcException.failed("inventory_full", "every slot is full and the hand holds " + Ser.id(p.getMainHandItem())
                    + ", which could take the click; drop (action_drop) or place one stack first, or pass the item to hold", d);
        }
        Inv.toHand(a, slot);
        standIn = true;
    }

    /**
     * A bucket acts on whatever its line of sight meets first. Aim so that this is the asked-for block (its fluid when
     * the bucket is empty), and refuse when something is in the way: lava poured on the wrong block is hard to undo.
     */
    private void aimBucket(Player p, Vec3 faceCentre) {
        boolean empty = net.neoforged.neoforge.fluids.FluidUtil.getFluidContained(p.getMainHandItem()).isEmpty();
        if (empty && !a.level().getFluidState(pos).isSource()) return;
        java.util.List<Vec3> aims = new java.util.ArrayList<>();
        if (!empty) aims.add(faceCentre);
        // The surface of a source lies a little below the top of its block.
        for (double y : new double[] {empty ? 0.85 : 0.98, 0.5, 0.15}) {
            for (double[] o : new double[][] {{0.5, 0.5}, {0.2, 0.5}, {0.8, 0.5}, {0.5, 0.2}, {0.5, 0.8}}) aims.add(new Vec3(pos.getX() + o[0], pos.getY() + y, pos.getZ() + o[1]));
        }
        BlockPos inTheWay = null;
        for (Vec3 aim : aims) {
            a.lookAt(aim);
            Vec3 eye = p.getEyePosition();
            BlockHitResult hit = a.level().clip(new ClipContext(eye, eye.add(p.getViewVector(1f).scale(p.blockInteractionRange())),
                    ClipContext.Block.OUTLINE, empty ? ClipContext.Fluid.SOURCE_ONLY : ClipContext.Fluid.NONE, p));
            if (hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK) continue;
            // A full bucket fills the space in front of the face it hits: naming that space works too.
            boolean there = hit.getBlockPos().equals(pos) ? empty || face == null || hit.getDirection() == face
                    : !empty && hit.getBlockPos().relative(hit.getDirection()).equals(pos);
            if (there) return;
            if (inTheWay == null) inTheWay = hit.getBlockPos();
        }
        JsonObject d = new JsonObject();
        if (inTheWay != null) d.add("in_the_way", Ser.block(a.level().getBlockState(inTheWay), false));
        if (inTheWay != null) d.getAsJsonObject("in_the_way").add("pos", Ser.pos(inTheWay));
        throw RpcException.failed("not_in_sight", "a bucket works along the line of sight, and " + pos.toShortString()
                + (face != null && !empty ? " (" + face.getName() + " face)" : "") + " cannot be seen from here"
                + (inTheWay == null ? "" : ": " + Ser.id(a.level().getBlockState(inTheWay)) + " at " + inTheWay.toShortString() + " is in the way")
                + "; stand somewhere else or name another block or face", d);
    }

    @Override
    public void onStop() {
        a.stopMoving();
        if (move != null) move.onStop();
    }
}

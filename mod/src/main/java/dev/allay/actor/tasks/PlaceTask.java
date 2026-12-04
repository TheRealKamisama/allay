package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Places the held (or a chosen) item at a position by clicking a neighbouring block face, exactly like a player.
 * Sneaks while clicking blocks that have their own use action (chests, machines) so their GUI doesn't open.
 */
public final class PlaceTask implements TaskRunner.Task {
    private final Actor a;
    private final BlockPos pos;
    private final @Nullable Predicate<ItemStack> item;
    private final @Nullable Direction preferredFace;
    private final boolean approach;
    private @Nullable MoveTask move;
    private @Nullable BlockHitResult hit;
    private BlockState before;
    private int step;
    private int clickedAt;
    private InteractionResult result = InteractionResult.PASS;

    public PlaceTask(Actor a, BlockPos pos, @Nullable Predicate<ItemStack> item, @Nullable Direction preferredFace, boolean approach) {
        this.a = a;
        this.pos = pos.immutable();
        this.item = item;
        this.preferredFace = preferredFace;
        this.approach = approach;
        this.before = a.level().getBlockState(pos);
    }

    @Override
    public String name() {
        return "place";
    }

    @Override
    public @Nullable Object tick(int tick) {
        Player p = a.player();
        switch (step) {
            case 0 -> {
                before = a.level().getBlockState(pos);
                if (!before.canBeReplaced()) {
                    throw RpcException.failed("occupied", "position is occupied by " + Ser.id(before) + "; mine it first");
                }
                if (!MineTask.inReach(p, pos)) {
                    if (!approach) throw RpcException.failed("out_of_reach", "position is out of reach");
                    if (move == null) move = MoveTask.reach(a, pos);
                    if (move.tick(tick) == null) return null;
                }
                if (p.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(pos))) {
                    throw RpcException.failed("inside_player", "the actor is standing in the target position");
                }
                if (item != null && !item.test(p.getMainHandItem())) {
                    int slot = Inv.find(p, item);
                    if (slot < 0) throw RpcException.failed("missing_item", "the item to place is not in the inventory");
                    Inv.toHand(a, slot);
                }
                if (p.getMainHandItem().isEmpty()) throw RpcException.failed("empty_hand", "nothing in hand to place");
                hit = support();
                if (hit == null) throw RpcException.failed("no_support", "no adjacent block to place against at " + pos.toShortString());
                boolean sneak = a.level().getBlockEntity(hit.getBlockPos()) != null || interactive(hit.getBlockPos());
                a.lookAt(hit.getLocation());
                if (sneak) a.move(0, 0, false, true, false);
                step = sneak ? 1 : 2;
                return null;
            }
            case 1 -> {
                // one tick so the server sees the sneak state
                step = 2;
                return null;
            }
            case 2 -> {
                a.lookAt(hit.getLocation());
                result = a.useItemOn(InteractionHand.MAIN_HAND, hit);
                a.stopMoving();
                clickedAt = tick;
                step = 3;
                return null;
            }
            default -> {
                BlockState now = a.level().getBlockState(pos);
                if (!now.equals(before)) return done(now);
                if (tick - clickedAt > 8) {
                    throw RpcException.failed("not_placed", "the block was not placed (interaction result: " + result + ")");
                }
                return null;
            }
        }
    }

    private boolean interactive(BlockPos p) {
        // Cheap heuristic for blocks without block entities that still react to use (doors, levers, crafting table ...)
        BlockState s = a.level().getBlockState(p);
        String id = Ser.id(s);
        return id.contains("door") || id.contains("lever") || id.contains("button") || id.contains("crafting_table")
                || id.contains("gate") || id.contains("bed") || id.contains("anvil") || id.contains("table");
    }

    private @Nullable BlockHitResult support() {
        Direction[] order = preferredFace != null
                ? new Direction[] {preferredFace.getOpposite()}
                : new Direction[] {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP};
        for (Direction d : order) {
            BlockPos n = pos.relative(d);
            BlockState ns = a.level().getBlockState(n);
            if (ns.isAir() || ns.canBeReplaced() || ns.getCollisionShape(a.level(), n).isEmpty()) continue;
            Direction face = d.getOpposite();
            Vec3 loc = Vec3.atCenterOf(n).add(Vec3.atLowerCornerOf(face.getNormal()).scale(0.5));
            return new BlockHitResult(loc, face, n, false);
        }
        return null;
    }

    private JsonObject done(BlockState now) {
        JsonObject o = new JsonObject();
        o.addProperty("placed", true);
        o.add("block", Ser.block(now, true));
        o.add("pos", Ser.pos(pos));
        return o;
    }

    @Override
    public void onStop() {
        a.stopMoving();
        if (move != null) move.onStop();
    }
}

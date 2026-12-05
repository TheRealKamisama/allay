package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Approach (optional) → pick the best tool → break the block → pick up the drops (optional). */
public final class MineTask implements TaskRunner.Task {
    private enum Phase { APPROACH, START, BREAK, COLLECT }

    private final Actor a;
    private final BlockPos pos;
    private final boolean approach;
    private final boolean collect;
    private Phase phase;
    private @Nullable MoveTask move;
    private @Nullable CollectTask collector;
    private Direction face = Direction.UP;
    private String blockId = "";
    private String tool = "hand";
    private Map<String, Integer> before = Map.of();
    private int phaseStart;

    /** Item spec the agent wants to break with (shears on banners), or null for the best tool. */
    private final @Nullable String toolSpec;

    public MineTask(Actor a, BlockPos pos, boolean approach, boolean collect) {
        this(a, pos, approach, collect, null);
    }

    public MineTask(Actor a, BlockPos pos, boolean approach, boolean collect, @Nullable String toolSpec) {
        this.toolSpec = toolSpec;
        this.a = a;
        this.pos = pos.immutable();
        this.approach = approach;
        this.collect = collect;
        this.phase = Phase.APPROACH;
    }

    @Override
    public String name() {
        return "mine";
    }

    @Override
    public String progress() {
        return phase.name().toLowerCase() + " " + blockId + " at " + pos.toShortString();
    }

    private boolean moved;
    private int expectedTicks = Integer.MAX_VALUE / 4;
    private boolean triedBareHand;
    private boolean treading;

    static boolean inReach(Player p, BlockPos pos) {
        return p.canInteractWithBlock(pos, -0.4);
    }

    @Override
    public @Nullable Object tick(int tick) throws Exception {
        Player p = a.player();
        switch (phase) {
            case APPROACH -> {
                BlockState st = a.level().getBlockState(pos);
                if (st.isAir()) throw RpcException.failed("already_air", "there is no block at " + pos.toShortString());
                if (st.getDestroySpeed(a.level(), pos) < 0) throw RpcException.failed("unbreakable", Ser.id(st) + " is unbreakable");
                blockId = Ser.id(st);
                // In reach but in the water: breaking there is 5-25x slower, so look for a dry spot first.
                // ... and never break the block we stand on when only water or air is under it.
                boolean onTopOfIt = p.blockPosition().below().equals(pos) && !dev.allay.actor.PathFinder.solidAt(a.level(), pos.below());
                if (!inReach(p, pos) || (approach && !moved && (p.isInWater() || onTopOfIt))) {
                    if (!approach) throw RpcException.failed("out_of_reach", "block is out of reach; move closer or pass approach=true");
                    if (move == null) move = MoveTask.reach(a, pos);
                    if (move.tick(tick) == null) return null;
                    moved = true;
                    if (!inReach(p, pos)) throw RpcException.failed("out_of_reach", "could not get within reach of " + pos.toShortString());
                }
                phase = Phase.START;
                return null;
            }
            case START -> {
                BlockState st = a.level().getBlockState(pos);
                if (toolSpec != null) {
                    // Modpacks give tools special drops (flint shears on banners give string): the agent decides.
                    int slot = Inv.find(p, dev.allay.api.Lookup.items(java.util.List.of(toolSpec)));
                    if (slot < 0) throw RpcException.failed("missing_tool", "no " + toolSpec + " in the inventory");
                    Inv.toHand(a, slot);
                } else {
                    int toolSlot = Inv.bestTool(p, st);
                    if (toolSlot >= 0) Inv.toHand(a, toolSlot);
                    else if (toolSlot == -2) tool = "none (no correct tool: the block will drop nothing)";
                }
                // Report what is really in hand: an agent may have selected something itself.
                net.minecraft.world.item.ItemStack held = p.getMainHandItem();
                if (!tool.startsWith("none")) tool = held.isEmpty() ? "hand" : Ser.id(held);
                if (before.isEmpty()) before = Inv.counts(p);
                float perTick = st.getDestroyProgress(p, a.level(), pos);
                expectedTicks = perTick > 0 ? (int) Math.ceil(1 / perTick) : Integer.MAX_VALUE / 4;
                Vec3 eye = p.getEyePosition();
                face = Direction.getNearest(eye.x - (pos.getX() + 0.5), eye.y - (pos.getY() + 0.5), eye.z - (pos.getZ() + 0.5));
                a.lookAt(Vec3.atCenterOf(pos).add(Vec3.atLowerCornerOf(face.getNormal()).scale(0.5)));
                if (!a.startBreaking(pos, face)) throw RpcException.failed("refused", "the game refused to break this block (protected area or game mode)");
                phase = Phase.BREAK;
                phaseStart = tick;
                return null;
            }
            case BREAK -> {
                a.lookAt(Vec3.atCenterOf(pos).add(Vec3.atLowerCornerOf(face.getNormal()).scale(0.5)));
                // Mining from the water: tread it, or the player sinks or drifts out of reach mid-break.
                if (p.isInWater() && !p.onGround()) {
                    a.move(0, 0, true, false, false);
                    treading = true;
                } else if (treading) {
                    a.stopMoving();
                    treading = false;
                }
                if (!inReach(p, pos)) throw RpcException.failed("out_of_reach", "moved out of reach while mining");
                if (!a.continueBreaking(pos, face)) {
                    if (tick - phaseStart > expectedTicks * 2L + 40) stalled(p, tick);
                    return null;
                }
                a.stopBreaking();
                if (treading) a.stopMoving();
                if (!collect) return result(tick);
                phase = Phase.COLLECT;
                collector = new CollectTask(a, Vec3.atCenterOf(pos), 4.0, 60);
                return null;
            }
            case COLLECT -> {
                // Drops spawn a tick later; CollectTask waits for them.
                Object r = collector.tick(tick);
                if (r == null) return null;
                JsonObject o = result(tick);
                if (r instanceof JsonObject c && c.has("items_left_behind")) o.add("items_left_behind", c.get("items_left_behind"));
                return o;
            }
        }
        return null;
    }

    private JsonObject result(int tick) {
        JsonObject o = new JsonObject();
        o.addProperty("broken", true);
        o.addProperty("block", blockId);
        o.add("pos", Ser.pos(pos));
        o.addProperty("tool", tool);
        o.addProperty("ticks", tick);
        o.add("inventory_change", Inv.diff(before, Inv.counts(a.player())));
        return o;
    }

    /**
     * Breaking makes no progress although it should. Some modpack items refuse to break other blocks (OceanBlock 2's
     * Barrel Smasher only smashes barrels), so try once with an empty hand, then give up with a reason.
     */
    private void stalled(Player p, int tick) {
        a.stopBreaking();
        if (!triedBareHand && toolSpec == null && !p.getMainHandItem().isEmpty()) {
            for (int i = 0; i < 9; i++) {
                if (p.getInventory().getItem(i).isEmpty()) {
                    triedBareHand = true;
                    a.selectHotbar(i);
                    phase = Phase.START;
                    return;
                }
            }
        }
        throw RpcException.failed("not_breaking", "the block is not breaking after " + (tick - phaseStart) + " ticks (about "
                + expectedTicks + " expected): the held item (" + Ser.id(p.getMainHandItem()) + ") or a protected area may "
                + "prevent it; try another item in hand");
    }

    @Override
    public void onStop() {
        if (move != null) move.onStop();
        if (collector != null) collector.onStop();
        a.stopBreaking();
        a.stopMoving();
    }
}

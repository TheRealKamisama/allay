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
    private enum Phase { APPROACH, START, BREAK, COLLECT, SETTLE }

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

    /** Break blocks even when they will drop nothing (no correct tool in the inventory). */
    public MineTask allowNoDrop(boolean allow) {
        this.allowNoDrop = allow;
        return this;
    }

    private boolean allowNoDrop;

    /** "a pickaxe (iron or better)" and the like, from the block's mineable and needs_*_tool tags. */
    static String neededTool(BlockState st) {
        String kind = st.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE) ? "a pickaxe"
                : st.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_AXE) ? "an axe"
                : st.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL) ? "a shovel"
                : st.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_HOE) ? "a hoe" : "the correct tool";
        String tier = st.is(net.minecraft.tags.BlockTags.NEEDS_DIAMOND_TOOL) ? " (diamond or better)"
                : st.is(net.minecraft.tags.BlockTags.NEEDS_IRON_TOOL) ? " (iron or better)"
                : st.is(net.minecraft.tags.BlockTags.NEEDS_STONE_TOOL) ? " (stone or better)" : "";
        return kind + tier;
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
        String s = phase.name().toLowerCase() + " " + blockId + " at " + pos.toShortString();
        return phase == Phase.BREAK && bestProgress > 0 ? s + " (" + Math.round(bestProgress * 100) + "%)" : s;
    }

    private boolean moved;
    private int expectedTicks = Integer.MAX_VALUE / 4;
    private boolean triedBareHand;
    private @Nullable JsonObject collected;
    private int settleStart;
    private float bestProgress;
    private int lastAdvance;
    private boolean treading;

    /** Search effort for the walk into reach. */
    private int maxNodes = 40_000;

    MineTask searchAtMost(int nodes) {
        maxNodes = nodes;
        return this;
    }

    /** Walking only to get off the block to break, which is already in reach. */
    private boolean steppingOff;

    private RpcException outOfReach(Player p) {
        double d = Math.sqrt(p.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)));
        return RpcException.failed("out_of_reach", pos.toShortString() + " is " + Ser.round(d) + " blocks from your eyes and your reach is "
                + Ser.round(p.blockInteractionRange()) + ": stand closer (action_move_to a spot beside it, or dig toward it first)");
    }

    private RpcException wouldFall() {
        JsonObject d = new JsonObject();
        Landing l = Landing.below(a.level(), pos);
        l.describe(d);
        return RpcException.failed("would_fall", "you stand on this block and there is no other spot to break it from; approach=false "
                + "breaks it and drops you " + l.text() + " (action_dig_down digs a whole shaft)", d);
    }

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
                // A walk that began is walked to its end: cut short, its keys stay pressed and carry us back onto the block.
                if (!inReach(p, pos) || (approach && !moved && (move != null || p.isInWater() || onTopOfIt))) {
                    if (!approach) throw outOfReach(p);
                    if (move == null) {
                        steppingOff = onTopOfIt && inReach(p, pos);
                        // A side step is near or not there: no long search for it.
                        move = MoveTask.reach(a, pos, steppingOff ? 4_000 : maxNodes);
                    }
                    try {
                        if (move.tick(tick) == null) return null;
                    } catch (RpcException e) {
                        // In a shaft there is no side to step to: say what breaking the floor means instead of "no path".
                        if (steppingOff) throw wouldFall();
                        if (!inReach(p, pos) || onTopOfIt) throw e;
                        a.stopMoving(); // did not get to the best spot, but close enough
                    }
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
                    else if (toolSlot == -2) {
                        if (!allowNoDrop) {
                            JsonObject d = new JsonObject();
                            d.addProperty("needs", neededTool(st));
                            throw RpcException.failed("needs_tool", Ser.id(st) + " drops nothing without " + neededTool(st)
                                    + " and the inventory has none: get one, or pass allow_no_drop=true to destroy it anyway", d);
                        }
                        tool = "none (no correct tool: the block will drop nothing)";
                    }
                    else if (Inv.crushes(p.getMainHandItem())) {
                        // A hand is as good as any tool here, but the hammer still in hand from the last block would
                        // crush this one (dirt to sand): put something harmless in hand.
                        int slot = harmlessSlot(p, st);
                        if (slot >= 0) Inv.toHand(a, slot);
                    }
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
                // A held item with no (or negative) break speed for this block never breaks it: OceanBlock 2's
                // Barrel Smasher on anything but barrels.
                if (perTick <= 0) {
                    stalled(p, tick);
                    return null;
                }
                lastAdvance = tick;
                bestProgress = 0;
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
                    // Stalled: no new high in break progress for 5 s (it keeps resetting, or a break the server
                    // refused came back). Without a progress reading, compare with the expected break time.
                    float pr = a.breakProgress();
                    if (pr > bestProgress + 1e-6f) {
                        bestProgress = pr;
                        lastAdvance = tick;
                    }
                    if (!Float.isNaN(pr) ? tick - lastAdvance > 100 : tick - phaseStart > expectedTicks * 2L + 40) stalled(p, tick);
                    return null;
                }
                a.stopBreaking();
                if (treading) a.stopMoving();
                if (!collect) return result(tick);
                phase = Phase.COLLECT;
                collector = new CollectTask(a, Vec3.atCenterOf(pos), 4.0, 120);
                return null;
            }
            case COLLECT -> {
                // Drops spawn a tick later; CollectTask waits for them.
                Object r = collector.tick(tick);
                if (r == null) return null;
                collected = r instanceof JsonObject c ? c : new JsonObject();
                phase = Phase.SETTLE;
                settleStart = tick;
                return null;
            }
            case SETTLE -> {
                // A pickup reaches the inventory a few ticks after the item entity vanishes (and with an integrated
                // server, a drop can appear late): wait briefly for it, so inventory_change is not reported empty.
                if (Inv.counts(p).equals(before) && tick - settleStart < 20) return null;
                JsonObject o = result(tick);
                for (String k : new String[] {"items_left_behind", "items_left", "drops_lost", "inventory_full", "note"}) {
                    if (collected != null && collected.has(k)) o.add(k, collected.get(k));
                }
                if (Inv.counts(p).equals(before) && !o.has("note") && !tool.startsWith("none")) {
                    o.addProperty("note", "nothing reached the inventory: the block dropped nothing, or the drop fell through a "
                            + "gap or into water before it could be picked up (world_entities types ['minecraft:item'])");
                }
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
        if (toolSpec == null && Inv.crushes(a.player().getMainHandItem())) {
            o.addProperty("note_tool", "the only right tool was a hammer, which crushes what it mines (drops may differ)");
        }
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
            triedBareHand = true;
            int slot = harmlessSlot(p, a.level().getBlockState(pos));
            if (slot >= 0) {
                Inv.toHand(a, slot);
                phase = Phase.START;
                return;
            }
        }
        throw RpcException.failed("not_breaking", "the block is not breaking after " + (tick - phaseStart) + " ticks (progress stuck at "
                + Math.round(bestProgress * 100) + "%): the held item (" + Ser.id(p.getMainHandItem()) + ") or a protected area may "
                + "prevent it; try another item in hand");
    }

    /** An empty hotbar slot, else any item that breaks like a hand (string, food) and cannot wear out; -1 if none. */
    private static int harmlessSlot(Player p, BlockState st) {
        for (int i = 0; i < 9; i++) if (p.getInventory().getItem(i).isEmpty()) return i;
        for (int i = 0; i < 36; i++) {
            net.minecraft.world.item.ItemStack s = p.getInventory().getItem(i);
            if (!s.isEmpty() && !s.isDamageableItem() && !Inv.crushes(s) && s.getDestroySpeed(st) >= 1.0f && i != p.getInventory().selected) return i;
        }
        return -1;
    }

    @Override
    public boolean interruptible() {
        return true;
    }

    @Override
    public void onPause() {
        a.stopBreaking();
        a.stopMoving();
    }

    @Override
    public void onStop() {
        if (move != null) move.onStop();
        if (collector != null) collector.onStop();
        a.stopBreaking();
        a.stopMoving();
    }
}

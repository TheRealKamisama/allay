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
    private @Nullable MoveTask aside;
    private int asides;
    /** The first click did nothing: a second one goes to another neighbour, with the sneak key held for longer. */
    private boolean retried;
    private @Nullable String openedInstead;
    private int holdUntil;
    private net.minecraft.world.inventory.@Nullable AbstractContainerMenu menuAtClick;
    private @Nullable BlockHitResult hit;
    private BlockState before;
    private int step;
    private int clickedAt;
    private InteractionResult result = InteractionResult.PASS;
    /** Desired final state: orientation properties are matched by predicting placement from each face and rotation. */
    private @Nullable BlockState want;
    private float[] rotation;
    /** Block state properties the agent asked for ({"facing": "west"}): applied to the held block's default state. */
    private @Nullable java.util.Map<String, String> wantProps;

    public PlaceTask withProperties(@Nullable java.util.Map<String, String> props) {
        this.wantProps = props == null || props.isEmpty() ? null : props;
        return this;
    }

    public PlaceTask withWanted(@Nullable BlockState want) {
        this.want = want;
        return this;
    }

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
                // The first click did work, the server was just slow to say so.
                if (retried && !a.level().getBlockState(pos).equals(before)) return done(a.level().getBlockState(pos));
                before = a.level().getBlockState(pos);
                if (!before.canBeReplaced()) {
                    throw RpcException.failed("occupied", "position is occupied by " + Ser.id(before) + "; mine it first");
                }
                if (!MineTask.inReach(p, pos)) {
                    if (!approach) throw RpcException.failed("out_of_reach", "position is out of reach");
                    if (move == null) move = MoveTask.reach(a, pos);
                    if (move.tick(tick) == null) return null;
                } else if (move != null) {
                    a.stopMoving(); // in reach before the walk was over: let go of its keys
                    move = null;
                }
                // Standing in the way (the walk or a pickup ended next to the spot): step back, then place.
                if (aside == null && inTheWay(p)) {
                    if (!approach) throw RpcException.failed("inside_player", "you are standing in the target position: move away or pass approach=true");
                    if (++asides > 2) throw RpcException.failed("inside_player", "you are standing in the target position and stepping aside did not clear it");
                    aside = MoveTask.reachClear(a, pos);
                }
                if (aside != null) {
                    if (aside.tick(tick) == null) return null;
                    aside = null;
                    if (inTheWay(p)) return null;
                }
                if (item != null && !item.test(p.getMainHandItem())) {
                    int slot = Inv.find(p, item);
                    if (slot < 0) throw RpcException.failed("missing_item", "the item to place is not in the inventory");
                    Inv.toHand(a, slot);
                }
                if (p.getMainHandItem().isEmpty()) throw RpcException.failed("empty_hand", "nothing in hand to place");
                hit = support();
                if (hit == null) throw RpcException.failed("no_support", "no adjacent block to place against at " + pos.toShortString());
                if (wantProps != null) want = wantedFromProps(p.getMainHandItem());
                if (want != null) orient(p);
                aim();
                if (retried || dev.allay.actor.BlockUse.reacts(a.level(), hit.getBlockPos())) a.move(0, 0, false, true, false);
                // Always wait one tick: the server must see the new rotation (and sneak state) before the click.
                holdUntil = tick + (retried ? 4 : 1);
                step = 1;
                return null;
            }
            case 1 -> {
                if (tick >= holdUntil) step = 2;
                return null;
            }
            case 2 -> {
                aim();
                menuAtClick = p.containerMenu;
                result = a.useItemOn(InteractionHand.MAIN_HAND, hit);
                a.stopMoving();
                clickedAt = tick;
                step = 3;
                return null;
            }
            default -> {
                BlockState now = a.level().getBlockState(pos);
                if (!now.equals(before)) return done(now);
                boolean opened = p.containerMenu != menuAtClick && p.containerMenu != p.inventoryMenu;
                if (tick - clickedAt <= 8 + a.serverAnswerTicks() && !opened) return null;
                if (opened) {
                    openedInstead = Ser.id(a.level().getBlockState(hit.getBlockPos()));
                    a.closeMenu();
                }
                // "Success" without a block, or a GUI: the neighbour took the click. Another neighbour may not.
                if (!retried && (opened || result.consumesAction())) {
                    retried = true;
                    step = 0;
                    return null;
                }
                throw notPlaced(p);
            }
        }
    }

    private boolean inTheWay(Player p) {
        return p.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(pos));
    }

    private RpcException notPlaced(Player p) {
        JsonObject d = new JsonObject();
        BlockState support = a.level().getBlockState(hit.getBlockPos());
        d.addProperty("result", result.toString().toLowerCase());
        d.addProperty("item", Ser.id(p.getMainHandItem()));
        d.addProperty("clicked", Ser.id(support));
        d.add("clicked_pos", Ser.pos(hit.getBlockPos()));
        d.addProperty("face", hit.getDirection().getName());
        if (openedInstead != null) d.addProperty("opened_instead", openedInstead);
        if (retried) d.addProperty("tries", 2);
        return RpcException.failed("not_placed", "the block was not placed (interaction result: " + result + ", clicking the "
                + hit.getDirection().getName() + " face of " + Ser.id(support) + " at " + hit.getBlockPos().toShortString() + "). "
                + (result == InteractionResult.FAIL
                        ? "The block itself refused the spot: multi-block machines need free space around it, some blocks a certain support"
                        : "Something else answered the click; try another neighbour (against) or check for a protected area"), d);
    }

    private void aim() {
        if (rotation != null) a.setRotation(rotation[0], rotation[1]);
        else a.lookAt(hit.getLocation());
    }

    /**
     * Chooses the support face and player rotation whose predicted placement matches the wanted orientation
     * (facing / axis / half properties). Prediction calls the block's own getStateForPlacement, so it works for
     * modded blocks too.
     */
    private void orient(Player p) {
        if (!(p.getMainHandItem().getItem() instanceof net.minecraft.world.item.BlockItem bi)) return;
        java.util.List<BlockHitResult> faces = supports();
        if (faces.isEmpty()) return;
        float oy = p.getYRot(), ox = p.getXRot();
        int bestScore = -1;
        BlockHitResult bestHit = hit;
        float[] bestRot = null;
        try {
            for (BlockHitResult h : faces) {
                for (float yaw : new float[] {0, 90, 180, -90}) {
                    for (float pitch : new float[] {0, 60, -60}) {
                        p.setYRot(yaw);
                        p.setXRot(pitch);
                        BlockState predicted;
                        try {
                            var ctx = new net.minecraft.world.item.context.BlockPlaceContext(p, InteractionHand.MAIN_HAND, p.getMainHandItem(), h);
                            predicted = bi.getBlock().getStateForPlacement(ctx);
                        } catch (RuntimeException e) {
                            continue;
                        }
                        int score = orientationScore(predicted);
                        if (score > bestScore) {
                            bestScore = score;
                            bestHit = h;
                            bestRot = new float[] {yaw, pitch};
                        }
                    }
                }
            }
        } finally {
            p.setYRot(oy);
            p.setXRot(ox);
        }
        hit = bestHit;
        rotation = bestRot;
    }

    /** How many orientation-like properties of the prediction match the wanted state. */
    private int orientationScore(@Nullable BlockState predicted) {
        if (predicted == null || want == null || predicted.getBlock() != want.getBlock()) return 0;
        int score = 1;
        for (var prop : want.getProperties()) {
            String n = prop.getName();
            boolean orientation = prop.getValueClass() == Direction.class || prop.getValueClass() == Direction.Axis.class
                    || n.equals("half") || n.equals("type") || n.equals("face") || n.equals("hinge") || n.equals("rotation");
            if (orientation && predicted.hasProperty(prop) && predicted.getValue(prop).equals(want.getValue(prop))) score += 2;
        }
        return score;
    }

    private java.util.List<BlockHitResult> supports() {
        java.util.List<BlockHitResult> out = new java.util.ArrayList<>();
        for (Direction d : Direction.values()) {
            BlockPos n = pos.relative(d);
            BlockState ns = a.level().getBlockState(n);
            if (ns.isAir() || ns.canBeReplaced() || ns.getCollisionShape(a.level(), n).isEmpty()) continue;
            Direction face = d.getOpposite();
            // Click the upper or lower part of side faces too: slabs and stairs pick their half from it.
            for (double dy : face.getAxis() == Direction.Axis.Y ? new double[] {0} : new double[] {0.25, -0.25}) {
                Vec3 loc = Vec3.atCenterOf(n).add(Vec3.atLowerCornerOf(face.getNormal()).scale(0.5)).add(0, dy, 0);
                out.add(new BlockHitResult(loc, face, n, false));
            }
        }
        return out;
    }

    private @Nullable BlockHitResult support() {
        Direction[] order = preferredFace != null
                ? new Direction[] {preferredFace.getOpposite()}
                : new Direction[] {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP};
        BlockHitResult best = null;
        int bestRank = -1;
        for (Direction d : order) {
            BlockPos n = pos.relative(d);
            BlockState ns = a.level().getBlockState(n);
            if (ns.isAir() || ns.canBeReplaced() || ns.getCollisionShape(a.level(), n).isEmpty()) continue;
            Direction face = d.getOpposite();
            Vec3 loc = Vec3.atCenterOf(n).add(Vec3.atLowerCornerOf(face.getNormal()).scale(0.5));
            BlockHitResult h = new BlockHitResult(loc, face, n, false);
            if (!retried) return h;
            // Second try: a neighbour that does nothing when clicked, else one other than the first, else the same again.
            int rank = !dev.allay.actor.BlockUse.reacts(a.level(), n) && !n.equals(hit.getBlockPos()) ? 2 : n.equals(hit.getBlockPos()) ? 0 : 1;
            if (rank > bestRank) {
                bestRank = rank;
                best = h;
            }
        }
        return best;
    }

    private BlockState wantedFromProps(ItemStack held) {
        if (!(held.getItem() instanceof net.minecraft.world.item.BlockItem bi)) {
            throw RpcException.invalidParams("state needs a block item in hand, not " + Ser.id(held));
        }
        BlockState st = bi.getBlock().defaultBlockState();
        for (var e : wantProps.entrySet()) {
            var prop = st.getBlock().getStateDefinition().getProperty(e.getKey());
            if (prop == null) {
                java.util.List<String> names = st.getProperties().stream().map(net.minecraft.world.level.block.state.properties.Property::getName).toList();
                throw RpcException.invalidParams("block " + Ser.id(st) + " has no property '" + e.getKey() + "'; it has " + names);
            }
            st = withValue(st, prop, e.getValue());
        }
        return st;
    }

    private static <T extends Comparable<T>> BlockState withValue(BlockState st,
            net.minecraft.world.level.block.state.properties.Property<T> prop, String value) {
        T v = prop.getValue(value).orElseThrow(() -> RpcException.invalidParams("'" + value + "' is not a value of " + prop.getName()
                + "; values: " + prop.getPossibleValues().stream().map(prop::getName).toList()));
        return st.setValue(prop, v);
    }

    /** Placed as wanted: every asked-for property (or, for a whole wanted state, the state itself). */
    private boolean matches(BlockState now) {
        if (wantProps == null) return now.equals(want);
        if (now.getBlock() != want.getBlock()) return false;
        for (String k : wantProps.keySet()) {
            var prop = now.getBlock().getStateDefinition().getProperty(k);
            if (prop == null || !now.getValue(prop).equals(want.getValue(prop))) return false;
        }
        return true;
    }

    private JsonObject done(BlockState now) {
        JsonObject o = new JsonObject();
        o.addProperty("placed", true);
        if (want != null && !matches(now)) {
            o.addProperty("orientation_matches", false);
            o.add("wanted", Ser.block(want, true));
        }
        o.add("block", Ser.block(now, true));
        o.add("pos", Ser.pos(pos));
        return o;
    }

    @Override
    public void onStop() {
        a.stopMoving();
        if (move != null) move.onStop();
        if (aside != null) aside.onStop();
    }
}

package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.PathFinder;
import dev.allay.actor.TaskRunner;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Builds straight up like a player: jump, and once the feet are above the free block under them, place a block there
 * (clicking the top of the block below), land on it, repeat. Stops at a ceiling. This is how a player reaches a ledge,
 * a roof or a tree top that walking cannot.
 */
public final class PillarTask implements TaskRunner.Task {
    /** Cheap full blocks to build with when the agent names none, in order of preference. */
    private static final String[] DEFAULT_BLOCKS = {"minecraft:dirt", "minecraft:cobblestone", "minecraft:netherrack",
            "minecraft:cobbled_deepslate", "minecraft:gravel", "minecraft:sand", "minecraft:stone"};

    private final Actor a;
    private final int height;
    private final @Nullable Predicate<ItemStack> item;
    private int built;
    private @Nullable BlockPos target;
    private int stepStart;
    private boolean placed;
    private int startY;
    private @Nullable BlockPos ceiling;
    private Map<String, Integer> before = Map.of();

    public PillarTask(Actor a, int height, @Nullable Predicate<ItemStack> item) {
        this.a = a;
        this.height = height;
        this.item = item;
        if (!a.canMove()) throw RpcException.unavailable("this actor cannot be moved from here");
    }

    @Override
    public String name() {
        return "pillar";
    }

    @Override
    public String progress() {
        return built + "/" + height + " blocks";
    }

    @Override
    public @Nullable Object tick(int tick) {
        Player p = a.player();
        if (tick <= 1) {
            startY = p.blockPosition().getY();
            before = Inv.counts(p);
        }
        if (target == null) {
            if (built >= height) return done("done");
            if (!p.onGround()) {
                if (tick - stepStart > 60) throw RpcException.failed("not_on_ground", "cannot pillar while falling, swimming or flying");
                a.stopMoving();
                return null;
            }
            // The first free block at or above the feet (standing on a slab, the feet are inside the slab's block).
            BlockPos feet = BlockPos.containing(p.getX(), p.getY() + 1e-3, p.getZ());
            if (!a.level().getBlockState(feet).canBeReplaced()) feet = feet.above();
            // Room to jump: the block over the head after rising one block must be free.
            BlockPos over = PathFinder.solidAt(a.level(), feet.above(1)) ? feet.above(1)
                    : PathFinder.solidAt(a.level(), feet.above(2)) ? feet.above(2) : null;
            if (over != null) {
                ceiling = over;
                if (built == 0) throw RpcException.failed("ceiling", "no room to jump at " + feet.toShortString() + ": "
                        + Ser.id(a.level().getBlockState(over)) + " at " + over.toShortString() + " is overhead; mine it or pillar elsewhere");
                return done("ceiling");
            }
            // Centre on the block first: the body is 0.6 wide, and off-centre it bumps into whatever hangs over the
            // neighbouring column and never jumps high enough.
            if (!Centering.tick(a, feet, tick, stepStart)) return null;
            a.stopMoving();
            int slot = slot(p);
            if (slot < 0) throw RpcException.failed("missing_item", built == 0
                    ? "no block to build with: pass item (dirt, cobblestone ...)" : "ran out of blocks after " + built);
            Inv.toHand(a, slot);
            target = feet;
            placed = false;
            stepStart = tick;
        }
        BlockPos t = target;
        if (!placed) {
            // A current keeps pushing while we rise: swim back to the middle meanwhile.
            if (p.isInWater()) {
                Centering.swim(a, t, 90f, true);
            } else {
                a.setRotation(p.getYRot(), 90f);
                a.move(0, 0, true, false, false);
            }
            // Feet above where the new block's top will be: place it, clicking the top face of what we stood on.
            if (p.getY() > t.getY() + 1.02 && a.level().getBlockState(t).canBeReplaced()) {
                BlockHitResult hit = new BlockHitResult(new Vec3(t.getX() + 0.5, t.getY(), t.getZ() + 0.5), Direction.UP, t.below(), false);
                a.useItemOn(InteractionHand.MAIN_HAND, hit);
                placed = true;
                stepStart = tick;
            } else if (tick - stepStart > 40 && !a.level().getFluidState(t).isEmpty()) {
                // Over 0.4 deep the game swims instead of jumping, and a swimmer's feet never clear a whole block.
                JsonObject d = new JsonObject();
                d.addProperty("in_water", true);
                d.addProperty("depth", Ser.round(a.level().getFluidState(t).getHeight(a.level(), t)));
                throw RpcException.failed("not_placed", "the water at " + t.toShortString() + " is too deep to jump from: place a block "
                        + "in the water next to you (action_place), step onto it and pillar from there, or stop the flow first", d);
            } else if (tick - stepStart > 40) {
                throw RpcException.failed("not_placed", "could not jump high enough to place a block at " + t.toShortString()
                        + (p.getY() % 1 > 0.01 ? " (standing on a slab or path: step onto a full block first)" : ""));
            }
            return null;
        }
        a.stopMoving();
        a.setRotation(p.getYRot(), 90f);
        if (tick - stepStart > 40) {
            if (a.level().getBlockState(t).canBeReplaced()) {
                throw RpcException.failed("not_placed", "the block at " + t.toShortString() + " was not placed (protected area?)");
            }
        }
        if (!a.level().getBlockState(t).canBeReplaced() && p.onGround() && p.getY() >= t.getY() + 0.9) {
            built++;
            target = null;
            stepStart = tick;
        } else if (tick - stepStart > 60) {
            throw RpcException.failed("not_landed", "did not land on the new block at " + t.toShortString());
        }
        return null;
    }

    private int slot(Player p) {
        if (item != null) return Inv.find(p, s -> item.test(s) && s.getItem() instanceof BlockItem);
        for (String id : DEFAULT_BLOCKS) {
            int s = Inv.find(p, st -> Ser.id(st).equals(id));
            if (s >= 0) return s;
        }
        return -1;
    }

    private JsonObject done(String why) {
        a.stopMoving();
        Player p = a.player();
        JsonObject o = new JsonObject();
        o.addProperty("built", built);
        o.addProperty("stopped", why);
        o.add("pos", Ser.vec(p.position()));
        o.addProperty("height_gained", p.blockPosition().getY() - startY);
        o.add("inventory_change", Inv.diff(before, Inv.counts(p)));
        if (ceiling != null) {
            o.add("ceiling", Ser.block(a.level().getBlockState(ceiling), false));
            o.getAsJsonObject("ceiling").add("pos", Ser.pos(ceiling));
            o.addProperty("note", "a block is overhead: mine it (action_mine) to keep going, or step aside");
        }
        return o;
    }

    @Override
    public void onStop() {
        a.stopMoving();
    }
}

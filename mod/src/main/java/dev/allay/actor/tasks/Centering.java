package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.bridge.RpcException;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;

/** Walks to the middle of the block the player stands on: the body is 0.6 wide, and off-centre it catches on the neighbours. */
final class Centering {
    private static final double CLOSE = 0.12, CLOSE_IN_WATER = 0.18;

    private Centering() {}

    static double off(Player p, BlockPos feet) {
        double dx = feet.getX() + 0.5 - p.getX(), dz = feet.getZ() + 0.5 - p.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }

    private static void face(Actor a, BlockPos feet, float pitch) {
        Player p = a.player();
        double dx = feet.getX() + 0.5 - p.getX(), dz = feet.getZ() + 0.5 - p.getZ();
        a.setRotation((float) Math.toDegrees(Math.atan2(-dx, dz)), pitch);
    }

    /**
     * Swims toward the middle against a current, harder the further off: a current pushes with up to 70% of what swimming
     * gives, so this settles a little downstream of the middle, where full strokes would shoot past it every time.
     */
    static void swim(Actor a, BlockPos feet, float pitch, boolean jump) {
        face(a, feet, pitch);
        a.move((float) Math.min(1, off(a.player(), feet) * 10), 0, jump, false, false);
    }

    /** One tick of it; true once centred. {@code since} is the tick the centring (or whatever led to it) began. */
    static boolean tick(Actor a, BlockPos feet, int tick, int since) {
        Player p = a.player();
        double off = off(p, feet);
        boolean water = p.isInWater();
        if (off <= (water ? CLOSE_IN_WATER : CLOSE)) return true;
        if (tick - since > (water ? 100 : 40)) {
            JsonObject d = new JsonObject();
            if (water) d.addProperty("in_water", true);
            throw RpcException.failed("not_centered", "could not stand in the middle of " + feet.toShortString()
                    + (water ? ": the current pushes you off; stop the flow (place a block where it comes from) or stand on a solid block first" : ""), d);
        }
        // On land sneak, never to walk off an edge. In water sneaking is slower than the current.
        if (water) {
            swim(a, feet, 0f, false);
        } else {
            face(a, feet, 0f);
            a.move(off > 0.3 ? 0.6f : 0.25f, 0, false, true, false);
        }
        return false;
    }
}

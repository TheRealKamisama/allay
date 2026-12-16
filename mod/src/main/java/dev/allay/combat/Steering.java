package dev.allay.combat;

import dev.allay.actor.Actor;
import dev.allay.actor.PathFinder;
import java.util.function.ToDoubleFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Moves the feet during a fight while the eyes stay on the enemy: rates 16 directions by what the fight wants and takes the
 * best one that is safe to walk, so that dodging never ends in lava or off a ledge.
 */
final class Steering {
    private static final int DIRECTIONS = 16, LOOK_AHEAD = 4;
    private static final Vec3[] DIRS = new Vec3[DIRECTIONS];

    static {
        for (int i = 0; i < DIRECTIONS; i++) {
            double a = 2 * Math.PI * i / DIRECTIONS;
            DIRS[i] = new Vec3(Math.cos(a), 0, Math.sin(a));
        }
    }

    private Steering() {}

    /**
     * @param dir  unit direction, or zero to stay
     * @param jump whether the first step goes up a block
     */
    record Step(Vec3 dir, boolean jump, double score) {
        boolean still() {
            return dir == Vec3.ZERO;
        }
    }

    /**
     * @param desire how good it is to go in a direction (also asked for {@link Vec3#ZERO}: staying)
     * @param openness how much free ground ahead counts; for running away
     */
    static Step choose(Player p, ToDoubleFunction<Vec3> desire, double openness) {
        PathFinder terrain = PathFinder.terrain(p.level());
        Step best = new Step(Vec3.ZERO, false, desire.applyAsDouble(Vec3.ZERO));
        for (Vec3 d : DIRS) {
            double want = desire.applyAsDouble(d);
            if (want + openness * LOOK_AHEAD <= best.score()) continue;
            int[] ahead = ahead(terrain, p, d);
            if (ahead[0] == 0) continue;
            double score = want + openness * ahead[0];
            if (score > best.score()) best = new Step(d, ahead[1] == 1, score);
        }
        return best;
    }

    /** {walkable blocks ahead (up to LOOK_AHEAD), 1 if the first step is a jump}. */
    private static int[] ahead(PathFinder terrain, Player p, Vec3 d) {
        BlockPos at = BlockPos.containing(p.getX(), p.getY() + 0.2, p.getZ());
        boolean inWater = p.isInWater();
        int n = 0, jump = 0;
        for (int i = 1; i <= LOOK_AHEAD; i++) {
            BlockPos c = BlockPos.containing(p.getX() + d.x * i, at.getY(), p.getZ() + d.z * i);
            if (c.getX() == at.getX() && c.getZ() == at.getZ()) {
                n = i;
                continue;
            }
            // A diagonal squeezes past two corners: both have to be open.
            if (c.getX() != at.getX() && c.getZ() != at.getZ()
                    && (!roomy(terrain, new BlockPos(c.getX(), at.getY(), at.getZ())) || !roomy(terrain, new BlockPos(at.getX(), at.getY(), c.getZ())))) break;
            if (terrain.standable(c)) {
                at = c;
            } else if (terrain.standable(c.above()) && terrain.passable(at.above(2)) && (inWater || p.onGround() || i > 1)) {
                if (n == 0 || i == 1) jump = 1;
                at = c.above();
            } else if (terrain.passable(c) && terrain.passable(c.above()) && terrain.standable(c.below())) {
                at = c.below();
            } else if (terrain.passable(c) && terrain.passable(c.above()) && terrain.passable(c.below()) && terrain.standable(c.below(2))) {
                at = c.below(2);
            } else {
                break;
            }
            n = i;
        }
        return new int[] {n, jump};
    }

    private static boolean roomy(PathFinder terrain, BlockPos p) {
        return terrain.passable(p) && terrain.passable(p.above());
    }

    /** Walks a step while looking at {@code face}, or, with null, looking (and sprinting) where it goes. */
    static void walk(Actor a, Step step, @Nullable Vec3 face, boolean jump) {
        Player p = a.player();
        boolean up = (jump || step.jump()) && (p.onGround() || p.isInWater()) || p.isInWater();
        if (step.still()) {
            if (face != null) a.lookAt(face);
            if (up) a.move(0, 0, true, false, false);
            else a.stopMoving();
            return;
        }
        if (face == null) {
            float yaw = (float) (Mth.atan2(step.dir().z, step.dir().x) * (180 / Math.PI)) - 90f;
            a.setRotation(Mth.wrapDegrees(yaw), 0);
            a.move(1, 0, up, false, true);
            return;
        }
        a.lookAt(face);
        float[] keys = keys(step.dir(), p.getYRot());
        a.move(keys[0], keys[1], up, false, false);
    }

    /** {forward, strafe} keys (each -1, 0 or 1, as on a keyboard) that walk along {@code dir} when looking at {@code yaw}. */
    static float[] keys(Vec3 dir, float yaw) {
        double r = Math.toRadians(yaw), sin = Math.sin(r), cos = Math.cos(r);
        double forward = dir.x * -sin + dir.z * cos, left = dir.x * cos + dir.z * sin;
        return new float[] {press(forward), press(left)};
    }

    private static float press(double v) {
        return v > 0.38 ? 1 : v < -0.38 ? -1 : 0;
    }
}

package dev.allay.combat;

import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Where to look so that a projectile meets a moving target: lead for its movement, and height for the drop. Pure math. */
public final class Ballistics {
    private Ballistics() {}

    /**
     * How a weapon's projectile flies, in blocks per tick. The game moves it by its velocity, then multiplies that by
     * {@code drag} and takes {@code gravity} off the vertical part. A speed of 0 means a beam: it goes straight, at once.
     */
    public record Shot(double speed, double gravity, double drag) {
        public static final Shot ARROW = new Shot(3.0, 0.05, 0.99);
        public static final Shot BEAM = new Shot(0, 0, 1);

        public boolean beam() {
            return speed <= 0;
        }
    }

    public record Aim(float yaw, float pitch, double ticks) {}

    private static final int MAX_TICKS = 120;

    /**
     * @param velocity the target's velocity relative to the shooter, blocks per tick
     * @return null when the projectile cannot get there
     */
    public static @Nullable Aim solve(Vec3 from, Vec3 target, Vec3 velocity, Shot shot) {
        if (shot.beam()) return aimAt(target.subtract(from), 0);
        double ticks = from.distanceTo(target) / shot.speed();
        Aim aim = null;
        for (int i = 0; i < 5; i++) {
            Vec3 d = target.add(velocity.scale(ticks)).subtract(from);
            double horizontal = Math.sqrt(d.x * d.x + d.z * d.z);
            double[] flight = elevation(horizontal, d.y, shot);
            if (flight == null) return null;
            float yaw = Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f);
            aim = new Aim(yaw, (float) -Math.toDegrees(flight[0]), flight[1]);
            if (Math.abs(flight[1] - ticks) < 0.05) break;
            ticks = flight[1];
        }
        return aim;
    }

    private static Aim aimAt(Vec3 d, double ticks) {
        double h = Math.sqrt(d.x * d.x + d.z * d.z);
        return new Aim(Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f), (float) -Math.toDegrees(Math.atan2(d.y, h)), ticks);
    }

    /** {angle above the horizon in radians, flight ticks} of the flat arc through (horizontal, up), or null. */
    private static double @Nullable [] elevation(double horizontal, double up, Shot s) {
        if (horizontal < 0.5) return new double[] {Math.atan2(up, horizontal), Math.abs(up) / s.speed()};
        double aimUp = up;
        double[] hit = null;
        for (int i = 0; i < 12; i++) {
            double angle = Math.atan2(aimUp, horizontal);
            hit = fly(angle, horizontal, s);
            if (hit == null) return null;
            double miss = up - hit[0];
            if (Math.abs(miss) < 0.02) return new double[] {angle, hit[1]};
            aimUp += miss;
            if (aimUp > horizontal * 4) return null; // steeper than any flat arc: out of range
        }
        return Math.abs(up - hit[0]) < 0.5 ? new double[] {Math.atan2(aimUp, horizontal), hit[1]} : null;
    }

    /** {height when it has flown {@code horizontal} blocks, ticks}, or null if it never gets that far. */
    static double @Nullable [] fly(double angle, double horizontal, Shot s) {
        double vx = Math.cos(angle) * s.speed(), vy = Math.sin(angle) * s.speed(), x = 0, y = 0;
        for (int t = 0; t < MAX_TICKS; t++) {
            if (x + vx >= horizontal) {
                double part = (horizontal - x) / vx;
                return new double[] {y + vy * part, t + part};
            }
            x += vx;
            y += vy;
            vx *= s.drag();
            vy = vy * s.drag() - s.gravity();
            if (vx < 1e-4) return null;
        }
        return null;
    }
}

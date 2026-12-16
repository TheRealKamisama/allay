package dev.allay.combat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

class BallisticsTest {
    private static final Vec3 EYE = new Vec3(0, 65.62, 0);

    /** Flies the projectile as the game does and returns how close it comes to the moving target. */
    private static double miss(Ballistics.Aim aim, Vec3 target, Vec3 velocity, Ballistics.Shot s) {
        double yaw = Math.toRadians(aim.yaw()), pitch = Math.toRadians(aim.pitch());
        Vec3 v = new Vec3(-Math.sin(yaw) * Math.cos(pitch), -Math.sin(pitch), Math.cos(yaw) * Math.cos(pitch)).scale(s.speed());
        Vec3 p = EYE;
        double best = 1e9;
        for (int t = 0; t < 100; t++) {
            for (int k = 0; k < 10; k++) {
                best = Math.min(best, p.add(v.scale(k / 10.0)).distanceTo(target.add(velocity.scale(t + k / 10.0))));
            }
            p = p.add(v);
            v = v.scale(s.drag()).subtract(0, s.gravity(), 0);
        }
        return best;
    }

    @Test
    void hitsStillAndMovingTargetsAtAnyRangeAndHeight() {
        Vec3 still = Vec3.ZERO, runs = new Vec3(0.2, 0, -0.15);
        for (Vec3 target : new Vec3[] {new Vec3(5, 65, 3), new Vec3(-20, 65, 12), new Vec3(30, 80, -10), new Vec3(8, 50, 25), new Vec3(0, 66, -40)}) {
            for (Vec3 vel : new Vec3[] {still, runs}) {
                for (Ballistics.Shot s : new Ballistics.Shot[] {Ballistics.Shot.ARROW, new Ballistics.Shot(1.6, 0.03, 0.99), new Ballistics.Shot(2, 0, 1)}) {
                    Ballistics.Aim aim = Ballistics.solve(EYE, target, vel, s);
                    assertNotNull(aim, target + " " + vel + " " + s);
                    double miss = miss(aim, target, vel, s);
                    assertTrue(miss < 0.4, "missed " + target + " moving " + vel + " by " + miss + " with " + s);
                }
            }
        }
    }

    @Test
    void refusesWhatIsOutOfRangeAndAimsBeamsStraight() {
        assertNull(Ballistics.solve(EYE, new Vec3(100, 65, 0), Vec3.ZERO, new Ballistics.Shot(0.8, 0.05, 0.99)));
        Ballistics.Aim beam = Ballistics.solve(EYE, EYE.add(10, 0, 0), new Vec3(1, 0, 0), Ballistics.Shot.BEAM);
        assertEquals(-90, beam.yaw(), 0.01);
        assertEquals(0, beam.pitch(), 0.01);
    }

    @Test
    void keysFollowADirectionWhateverTheView() {
        for (int yaw = -180; yaw < 180; yaw += 45) {
            for (int k = 0; k < 8; k++) {
                double a = Math.PI * k / 4;
                Vec3 want = new Vec3(Math.cos(a), 0, Math.sin(a));
                float[] keys = Steering.keys(want, yaw);
                double r = Math.toRadians(yaw);
                // Entity.getInputVector: strafe along (cos, sin), forward along (-sin, cos)
                Vec3 got = new Vec3(keys[1] * Math.cos(r) - keys[0] * Math.sin(r), 0, keys[0] * Math.cos(r) + keys[1] * Math.sin(r)).normalize();
                assertTrue(got.dot(want) > 0.99, "yaw " + yaw + " wanted " + want + " got " + got);
            }
        }
    }
}

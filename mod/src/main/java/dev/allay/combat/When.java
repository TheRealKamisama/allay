package dev.allay.combat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.allay.bridge.RpcException;
import java.util.Map;
import java.util.Set;
import org.jetbrains.annotations.Nullable;

/**
 * A condition in a tactic ({@code "when": {...}}): plain data compared with the state of the fight, every key has to hold.
 * This is what lets an agent describe a reaction once and have the mod carry it out within a tick.
 */
public final class When {
    /** What conditions can look at. Health values are fractions of the maximum. */
    public record Situation(double health, double targetHealth, double distance, int threats, boolean incomingProjectile,
                            boolean targetUsingItem, boolean targetOnGround, double seconds, String targetPose,
                            Map<String, String> targetData, Set<String> effects, Set<String> targetEffects) {}

    static final Set<String> KEYS = Set.of("health_below", "health_above", "target_health_below", "target_health_above",
            "distance_below", "distance_above", "threats_at_least", "incoming_projectile", "target_using_item", "target_on_ground",
            "after_s", "target_pose", "target_data", "missing_effect", "target_missing_effect");

    private final JsonObject spec;

    private When(JsonObject spec) {
        this.spec = spec;
    }

    /** @throws RpcException on an unknown key or a value of the wrong kind, so that a typo is not a condition that never holds */
    public static When parse(@Nullable JsonObject spec) {
        JsonObject o = spec == null ? new JsonObject() : spec;
        for (String k : o.keySet()) {
            if (!KEYS.contains(k)) throw RpcException.invalidParams("unknown condition '" + k + "'; valid: " + String.join(", ", new java.util.TreeSet<>(KEYS)));
        }
        When w = new When(o);
        try {
            w.holds(new Situation(1, 1, 5, 1, false, false, true, 0, "standing", Map.of(), Set.of(), Set.of()));
            for (Map.Entry<String, JsonElement> e : o.entrySet()) w.one(e.getKey(), e.getValue(),
                    new Situation(1, 1, 5, 1, false, false, true, 0, "standing", Map.of(), Set.of(), Set.of()));
        } catch (RuntimeException e) {
            throw RpcException.invalidParams("bad condition value in " + o + ": " + e.getMessage());
        }
        return w;
    }

    public boolean holds(Situation s) {
        for (Map.Entry<String, JsonElement> e : spec.entrySet()) if (!one(e.getKey(), e.getValue(), s)) return false;
        return true;
    }

    private boolean one(String key, JsonElement v, Situation s) {
        return switch (key) {
            case "health_below" -> s.health() < v.getAsDouble();
            case "health_above" -> s.health() > v.getAsDouble();
            case "target_health_below" -> s.targetHealth() < v.getAsDouble();
            case "target_health_above" -> s.targetHealth() > v.getAsDouble();
            case "distance_below" -> s.distance() < v.getAsDouble();
            case "distance_above" -> s.distance() > v.getAsDouble();
            case "threats_at_least" -> s.threats() >= v.getAsInt();
            case "incoming_projectile" -> s.incomingProjectile() == v.getAsBoolean();
            case "target_using_item" -> s.targetUsingItem() == v.getAsBoolean();
            case "target_on_ground" -> s.targetOnGround() == v.getAsBoolean();
            case "after_s" -> s.seconds() >= v.getAsDouble();
            case "target_pose" -> s.targetPose().equals(v.getAsString());
            case "target_data" -> {
                boolean all = true;
                for (Map.Entry<String, JsonElement> d : v.getAsJsonObject().entrySet()) {
                    all &= d.getValue().getAsString().equals(s.targetData().get(d.getKey()));
                }
                yield all;
            }
            case "missing_effect" -> !s.effects().contains(v.getAsString());
            case "target_missing_effect" -> !s.targetEffects().contains(v.getAsString());
            default -> false;
        };
    }
}

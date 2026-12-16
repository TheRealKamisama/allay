package dev.allay.combat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.allay.bridge.RpcException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jetbrains.annotations.Nullable;

/**
 * How to fight, as data. Tactics are layered as JSON objects (defaults, then the preset for the mob, then what the agent
 * passed, then active phases), later ones replacing single keys, and then read into this record.
 */
public record Tactic(Style style, @Nullable String weapon, @Nullable String rangedWeapon, double minDistance, double maxDistance,
                     boolean strafe, boolean crits, boolean shield, boolean dodge, boolean avoid, double healBelow, double retreatBelow,
                     List<String> focus, List<Ability> abilities, List<Phase> phases, String notes) {

    public enum Style {
        /** Shoot from afar, hit what comes close. */
        AUTO,
        /** Stay in reach and hit on every full cooldown. */
        MELEE,
        /** Step in for a hit and out again while the weapon recharges: for what explodes or hits hard. */
        HIT_AND_RUN,
        /** Keep the distance and shoot; run from whatever gets close. */
        RANGED,
        /** Do not hit at all: shield, dodge and get away until it is over. */
        DEFEND
    }

    /** Something to use besides the weapon, when its condition holds: an item, or a mod's key binding (client only). */
    public record Ability(@Nullable String item, @Nullable String key, When when, double everySeconds, int holdTicks, String aim) {}

    /** Keys that replace the tactic's own while the condition holds. */
    public record Phase(When when, JsonObject set) {}

    private static final Set<String> KEYS = Set.of("style", "weapon", "ranged_weapon", "distance", "strafe", "crits", "shield", "dodge",
            "avoid", "heal_below", "retreat_below", "focus", "abilities", "phases", "notes");
    private static final Set<String> ABILITY_KEYS = Set.of("item", "key", "when", "every_s", "hold_ticks", "aim");
    private static final Set<String> AIMS = Set.of("target", "up", "down", "away");

    /** {@code over}'s keys replace those of {@code base}; neither is changed. */
    public static JsonObject merge(JsonObject base, @Nullable JsonObject over) {
        JsonObject o = base.deepCopy();
        if (over != null) for (Map.Entry<String, JsonElement> e : over.entrySet()) o.add(e.getKey(), e.getValue());
        return o;
    }

    public static Tactic parse(JsonObject o) {
        keys(o, KEYS, "tactic");
        try {
            double min = 7, max = 16;
            if (o.has("distance")) {
                var d = o.getAsJsonArray("distance");
                if (d.size() != 2) throw new IllegalArgumentException("distance is [min, max]");
                min = d.get(0).getAsDouble();
                max = d.get(1).getAsDouble();
                if (min < 0 || max < min + 1 || max > 64) throw new IllegalArgumentException("distance needs 0 <= min, min + 1 <= max <= 64");
            }
            List<Ability> abilities = new ArrayList<>();
            if (o.has("abilities")) for (JsonElement e : o.getAsJsonArray("abilities")) abilities.add(ability(e.getAsJsonObject()));
            List<Phase> phases = new ArrayList<>();
            if (o.has("phases")) {
                for (JsonElement e : o.getAsJsonArray("phases")) {
                    JsonObject ph = e.getAsJsonObject();
                    keys(ph, Set.of("when", "set"), "phase");
                    if (!ph.has("when") || !ph.has("set")) throw new IllegalArgumentException("a phase needs 'when' and 'set'");
                    JsonObject set = ph.getAsJsonObject("set");
                    if (set.has("phases")) throw new IllegalArgumentException("a phase cannot set phases");
                    parse(set); // report mistakes now, not in the middle of the fight
                    phases.add(new Phase(When.parse(ph.getAsJsonObject("when")), set));
                }
            }
            List<String> focus = new ArrayList<>();
            if (o.has("focus")) for (JsonElement e : o.getAsJsonArray("focus")) focus.add(e.getAsString());
            return new Tactic(style(str(o, "style", "auto")), str(o, "weapon", null), str(o, "ranged_weapon", null), min, max,
                    bool(o, "strafe", true), bool(o, "crits", true), bool(o, "shield", true), bool(o, "dodge", true), bool(o, "avoid", false),
                    fraction(o, "heal_below", 0.5), fraction(o, "retreat_below", 0.25), focus, abilities, phases, str(o, "notes", ""));
        } catch (RpcException e) {
            throw e;
        } catch (RuntimeException e) {
            throw RpcException.invalidParams("bad tactic: " + e.getMessage());
        }
    }

    private static Ability ability(JsonObject a) {
        keys(a, ABILITY_KEYS, "ability");
        if (a.has("item") == a.has("key")) throw new IllegalArgumentException("an ability needs either 'item' or 'key'");
        String aim = str(a, "aim", "target");
        if (!AIMS.contains(aim)) throw new IllegalArgumentException("ability aim must be one of " + String.join(", ", AIMS));
        return new Ability(str(a, "item", null), str(a, "key", null), When.parse(a.has("when") ? a.getAsJsonObject("when") : null),
                a.has("every_s") ? Math.max(0.2, a.get("every_s").getAsDouble()) : 5,
                a.has("hold_ticks") ? Math.max(0, Math.min(200, a.get("hold_ticks").getAsInt())) : 0, aim);
    }

    static Style style(String s) {
        try {
            return Style.valueOf(s.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw RpcException.invalidParams("unknown style '" + s + "'; valid: auto, melee, hit_and_run, ranged, defend");
        }
    }

    static void keys(JsonObject o, Set<String> valid, String what) {
        for (String k : o.keySet()) {
            if (!valid.contains(k)) throw RpcException.invalidParams("unknown " + what + " key '" + k + "'; valid: " + String.join(", ", new java.util.TreeSet<>(valid)));
        }
    }

    private static @Nullable String str(JsonObject o, String k, @Nullable String dflt) {
        return o.has(k) ? o.get(k).getAsString() : dflt;
    }

    private static boolean bool(JsonObject o, String k, boolean dflt) {
        if (!o.has(k)) return dflt;
        if (!o.get(k).getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException(k + " must be true or false");
        return o.get(k).getAsBoolean();
    }

    private static double fraction(JsonObject o, String k, double dflt) {
        if (!o.has(k)) return dflt;
        double d = o.get(k).getAsDouble();
        if (d < 0 || d > 1) throw new IllegalArgumentException(k + " is a fraction of the maximum health, 0 to 1");
        return d;
    }
}

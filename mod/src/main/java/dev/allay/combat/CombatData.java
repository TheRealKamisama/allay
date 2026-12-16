package dev.allay.combat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.allay.bridge.RpcException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tactics per mob and profiles per weapon, from the jar ({@code /allay_combat}) and from
 * {@code config/allaymcp/combat/*.json}. User files win over built-in ones.
 *
 * <pre>{@code
 * {
 *   "tactics": [{"id": "mymod:golem", "match": ["mymod:golem"], "tactic": {"style": "hit_and_run", "notes": "..."}}],
 *   "weapons": [{"items": ["mymod:fire_staff"], "use": "click", "cooldown_ticks": 20, "range": 24, "damage": 8}]
 * }
 * }</pre>
 */
public final class CombatData {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/combat");
    private static final List<String> BUILTIN = List.of("vanilla");
    private static final Set<String> USES = Set.of("melee", "draw", "crossbow", "click", "hold", "key");

    /** A preset: which mobs ({@code ns:path}, {@code ns:*}) it is for, and the tactic keys it sets. */
    public record Preset(String id, List<String> match, JsonObject tactic, String origin) {}

    /** How to use a weapon the game cannot describe by itself. Unset numbers are negative. */
    public record Profile(List<String> items, String use, @Nullable String key, int drawTicks, int cooldownTicks, double range, double damage,
                          double speed, double gravity, boolean ammoFree, String origin) {}

    private static volatile List<Preset> presets = List.of();
    private static volatile List<Profile> profiles = List.of();
    private static volatile List<String> errors = List.of();

    private CombatData() {}

    public static List<Preset> presets() {
        return presets;
    }

    public static List<Profile> profiles() {
        return profiles;
    }

    public static List<String> errors() {
        return errors;
    }

    public static synchronized void reload(Path configDir) {
        List<Preset> ps = new ArrayList<>();
        List<Profile> ws = new ArrayList<>();
        List<String> errs = new ArrayList<>();
        Path dir = configDir.resolve("allaymcp/combat");
        // User files first: the first match wins.
        if (Files.isDirectory(dir)) {
            try (Stream<Path> files = Files.list(dir)) {
                for (Path f : files.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                    String name = f.getFileName().toString();
                    try {
                        read(JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)), name, ps, ws, errs);
                    } catch (Exception e) {
                        errs.add(name + ": " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                errs.add("combat folder: " + e.getMessage());
            }
        }
        for (String name : BUILTIN) {
            try (InputStream in = CombatData.class.getResourceAsStream("/allay_combat/" + name + ".json")) {
                if (in == null) throw new IOException("missing from the jar");
                read(JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)), "builtin:" + name, ps, ws, errs);
            } catch (Exception e) {
                errs.add("builtin " + name + ": " + e.getMessage());
            }
        }
        presets = List.copyOf(ps);
        profiles = List.copyOf(ws);
        errors = List.copyOf(errs);
        if (!errs.isEmpty()) LOG.warn("Combat data problems: {}", errs);
    }

    /** One bad entry is reported and skipped; the rest of its file still counts. */
    private static void read(JsonElement root, String origin, List<Preset> ps, List<Profile> ws, List<String> errs) {
        JsonObject o = root.getAsJsonObject();
        Tactic.keys(o, Set.of("tactics", "weapons"), "file");
        if (o.has("tactics")) {
            for (JsonElement e : o.getAsJsonArray("tactics")) {
                try {
                    JsonObject t = e.getAsJsonObject();
                    Tactic.keys(t, Set.of("id", "match", "tactic"), "preset");
                    JsonObject tactic = t.getAsJsonObject("tactic");
                    Tactic.parse(tactic);
                    ps.add(new Preset(t.get("id").getAsString(), strings(t, "match"), tactic, origin));
                } catch (RuntimeException ex) {
                    errs.add(origin + " tactic: " + ex.getMessage());
                }
            }
        }
        if (o.has("weapons")) {
            for (JsonElement e : o.getAsJsonArray("weapons")) {
                try {
                    ws.add(profile(e.getAsJsonObject(), origin));
                } catch (RuntimeException ex) {
                    errs.add(origin + " weapon: " + ex.getMessage());
                }
            }
        }
    }

    /** Reads a weapon profile; {@code items} may be left out when the agent passes one for the weapon it named. */
    public static Profile profile(JsonObject w, String origin) {
        Tactic.keys(w, Set.of("items", "use", "key", "draw_ticks", "cooldown_ticks", "range", "damage", "speed", "gravity", "no_ammo"), "weapon");
        String use = w.has("use") ? w.get("use").getAsString() : "click";
        if (!USES.contains(use)) throw RpcException.invalidParams("unknown weapon use '" + use + "'; valid: " + String.join(", ", new java.util.TreeSet<>(USES)));
        if (use.equals("key") != w.has("key")) throw RpcException.invalidParams("a weapon has a 'key' exactly when its use is 'key'");
        return new Profile(strings(w, "items"), use, w.has("key") ? w.get("key").getAsString() : null, (int) num(w, "draw_ticks"),
                (int) num(w, "cooldown_ticks"), num(w, "range"), num(w, "damage"), num(w, "speed"), num(w, "gravity"),
                w.has("no_ammo") && w.get("no_ammo").getAsBoolean(), origin);
    }

    private static double num(JsonObject o, String k) {
        return o.has(k) ? o.get(k).getAsDouble() : -1;
    }

    private static List<String> strings(JsonObject o, String k) {
        List<String> l = new ArrayList<>();
        if (o.has(k)) for (JsonElement e : o.getAsJsonArray(k)) l.add(e.getAsString());
        return l;
    }

    static boolean matches(List<String> patterns, String id) {
        for (String p : patterns) if (p.equals(id) || (p.endsWith("*") && id.startsWith(p.substring(0, p.length() - 1)))) return true;
        return false;
    }

    public static @Nullable Preset presetFor(String entityType) {
        for (Preset p : presets) if (matches(p.match(), entityType)) return p;
        return null;
    }

    public static @Nullable Profile profileFor(String item) {
        for (Profile p : profiles) if (matches(p.items(), item)) return p;
        return null;
    }
}

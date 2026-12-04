package dev.allay.bridge;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/** Permission scopes a token or tunnelled player can hold. See docs/protocol.md. */
public enum Scope {
    /** Observation only. */
    READ,
    /** Actions a normal player could take (move, mine, place, use, menus, chat). */
    ACT,
    /** Multi-block helpers (blueprint placement). */
    BUILD,
    /** Spawn and control server-side bot players. */
    BOT,
    /** Commands, teleports, creative-style edits. Implies every other scope. */
    ADMIN;

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Scope parse(String s) {
        return valueOf(s.trim().toUpperCase(Locale.ROOT));
    }

    public static Set<Scope> parseAll(Iterable<String> names) {
        EnumSet<Scope> out = EnumSet.noneOf(Scope.class);
        for (String n : names) {
            if (n != null && !n.isBlank()) out.add(parse(n));
        }
        return out;
    }

    public static boolean allows(Set<Scope> held, Scope needed) {
        return held.contains(needed) || held.contains(ADMIN);
    }
}

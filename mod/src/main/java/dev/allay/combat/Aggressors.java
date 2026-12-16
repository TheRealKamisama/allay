package dev.allay.combat;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.player.Player;
import org.jetbrains.annotations.Nullable;

/**
 * Which players attacked this one lately. Where the agent named no target, only these players are opponents: nobody is
 * fought for being near, and one who stops is left alone after {@link #MEMORY} ticks.
 */
final class Aggressors {
    static final int MEMORY = 20 * 30;

    private record Hits(long last, int count, float damage) {}

    /** Per controlled player and side (in singleplayer the client and the server see the same player). */
    private static final class Memory {
        final Map<UUID, Hits> hits = new ConcurrentHashMap<>();
        @Nullable DamageSource seen;
        float health;
    }

    private static final Map<String, Memory> ALL = new ConcurrentHashMap<>();

    private Aggressors() {}

    private static Memory of(Player me) {
        return ALL.computeIfAbsent((me.level().isClientSide ? "c" : "s") + me.getUUID(), k -> new Memory());
    }

    /** Once per tick. Returns the player that just hit this one, or null. */
    static @Nullable Player watch(Player me) {
        Memory m = of(me);
        DamageSource src = me.getLastDamageSource();
        float lost = Math.max(0, m.health - me.getHealth());
        m.health = me.getHealth();
        if (src == null || src == m.seen) return null;
        m.seen = src;
        if (!(src.getEntity() instanceof Player other) || other == me) return null;
        long now = me.level().getGameTime();
        Hits h = m.hits.get(other.getUUID());
        boolean fresh = h == null || now - h.last() > MEMORY || now < h.last();
        m.hits.put(other.getUUID(), new Hits(now, fresh ? 1 : h.count() + 1, fresh ? lost : h.damage() + lost));
        return other;
    }

    static boolean is(Player me, Player other) {
        return hits(me, other) != null;
    }

    /** More than a slip of the hand: hit twice, or once for a fifth of the health. */
    static boolean inEarnest(Player me, Player other) {
        Hits h = hits(me, other);
        return h != null && (h.count() >= 2 || h.damage() >= me.getMaxHealth() * 0.2f);
    }

    private static @Nullable Hits hits(Player me, Player other) {
        Hits h = of(me).hits.get(other.getUUID());
        long now = me.level().getGameTime();
        return h != null && now >= h.last() && now - h.last() <= MEMORY ? h : null;
    }

    /** After a death the quarrel is over. */
    static void forget(Player me) {
        of(me).hits.clear();
    }
}

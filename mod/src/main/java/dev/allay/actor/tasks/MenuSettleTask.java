package dev.allay.actor.tasks;

import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import java.util.Map;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

/**
 * Clicks in a menu, then waits for the server's answer before reporting. Vanilla menus predict a shift-click on the
 * client, but many modded ones (Applied Energistics among them) move items only on the server, so right after the click
 * the client still shows the old slots: reporting then would call a successful move a failure.
 *
 * <p>Done once the inventory changed and then stayed the same for {@link #STABLE} ticks, or after {@link #MAX_WAIT}
 * ticks without any change (nothing moved, or a rejected move that the server undid).
 */
public final class MenuSettleTask implements TaskRunner.Task {
    static final int STABLE = 3, MAX_WAIT = 20;

    private final Actor a;
    private final String name;
    private final Runnable clicks;
    private final Supplier<Object> report;
    private Map<String, Integer> start = Map.of(), last = Map.of();
    private int changedAt = -1;

    public MenuSettleTask(Actor a, String name, Runnable clicks, Supplier<Object> report) {
        this.a = a;
        this.name = name;
        this.clicks = clicks;
        this.report = report;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public @Nullable Object tick(int tick) {
        Map<String, Integer> now = Inv.counts(a.player());
        if (tick <= 1) {
            start = now;
            clicks.run();
            last = Inv.counts(a.player());
            if (!last.equals(start)) changedAt = tick;
            return null;
        }
        if (!now.equals(last)) {
            last = now;
            changedAt = tick;
            return null;
        }
        if (changedAt >= 0 ? tick - changedAt >= STABLE : tick > MAX_WAIT) return report.get();
        return null;
    }
}

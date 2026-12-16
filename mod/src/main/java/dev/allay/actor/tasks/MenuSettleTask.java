package dev.allay.actor.tasks;

import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import java.util.function.Supplier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/**
 * Clicks in a menu, then waits for the server's answer before reporting. What a client's menu shows right after a click is
 * a guess, and it can be wrong both ways: many modded menus (Applied Energistics among them) move items only on the server,
 * so a successful move still looks like none; and a machine's server side can refuse what its client side accepted, so a
 * refused move looks like a success until the correction arrives a round trip later.
 *
 * <p>The server never confirms an accepted click, so all there is to go by is time: done once nothing in the menu changed
 * for a round trip plus a margin. Where actions run on the server itself there is nothing to wait for but the menu.
 */
public final class MenuSettleTask implements TaskRunner.Task {
    /** Quiet ticks needed after a change, on top of the round trip. */
    static final int STABLE_SERVER = 3, STABLE_CLIENT = 7;
    /** Quiet ticks before concluding that nothing moved at all (a move only the server makes can come later). */
    static final int MAX_WAIT = 20;

    private final Actor a;
    private final String name;
    private final Runnable clicks;
    private final Supplier<Object> report;
    private int last;
    private int changedAt;
    private boolean changed;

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

    /** Everything in the menu and the inventory, and the stack on the cursor, as one number. */
    private static int snapshot(Player p) {
        int h = Inv.counts(p).hashCode();
        for (var slot : p.containerMenu.slots) h = 31 * h + hash(slot.getItem());
        return 31 * h + hash(p.containerMenu.getCarried());
    }

    private static int hash(ItemStack st) {
        return st.isEmpty() ? 0 : 31 * ItemStack.hashItemAndComponents(st) + st.getCount();
    }

    @Override
    public @Nullable Object tick(int tick) {
        Player p = a.player();
        if (tick <= 1) {
            int before = snapshot(p);
            clicks.run();
            last = snapshot(p);
            changed = last != before;
            changedAt = tick;
            return null;
        }
        int now = snapshot(p);
        if (now != last) {
            last = now;
            changed = true;
            changedAt = tick;
        }
        int answer = a.serverAnswerTicks();
        int quiet = (a.isClientSide() ? STABLE_CLIENT : STABLE_SERVER) + answer;
        // A working machine keeps changing its own slots: it must not hold the report back for ever.
        if (tick > 2 * quiet + 2 * MAX_WAIT) return report.get();
        return tick - changedAt >= (changed ? quiet : Math.max(MAX_WAIT, answer + 12)) ? report.get() : null;
    }
}

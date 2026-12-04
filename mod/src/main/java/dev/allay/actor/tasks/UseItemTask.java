package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.bridge.RpcException;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/** Uses the held item in the air: eat, drink, throw, draw a bow (held for {@code holdTicks}), open a tool's GUI. */
public final class UseItemTask implements TaskRunner.Task {
    private final Actor a;
    private final @Nullable Predicate<ItemStack> item;
    private final InteractionHand hand;
    private final int holdTicks;
    private int started = -1;
    private InteractionResult result = InteractionResult.PASS;
    private Map<String, Integer> before = Map.of();

    public UseItemTask(Actor a, @Nullable Predicate<ItemStack> item, InteractionHand hand, int holdTicks) {
        this.a = a;
        this.item = item;
        this.hand = hand;
        this.holdTicks = holdTicks;
    }

    @Override
    public String name() {
        return "use_item";
    }

    @Override
    public @Nullable Object tick(int tick) {
        Player p = a.player();
        if (started < 0) {
            if (item != null && !item.test(p.getItemInHand(hand))) {
                if (hand != InteractionHand.MAIN_HAND) throw RpcException.invalidParams("item selection only works for the main hand");
                int slot = Inv.find(p, item);
                if (slot < 0) throw RpcException.failed("missing_item", "the item is not in the inventory");
                Inv.toHand(a, slot);
            }
            before = Inv.counts(p);
            result = a.useItem(hand);
            started = tick;
            if (p.isUsingItem()) a.holdUse(true);
            return null;
        }
        int held = tick - started;
        boolean finished = !p.isUsingItem() && held > 1;
        if (finished || held >= holdTicks) {
            a.holdUse(false);
            JsonObject o = new JsonObject();
            o.addProperty("result", result.toString().toLowerCase());
            o.addProperty("held_ticks", held);
            o.add("inventory_change", Inv.diff(before, Inv.counts(p)));
            o.addProperty("food", p.getFoodData().getFoodLevel());
            o.addProperty("health", p.getHealth());
            return o;
        }
        return null;
    }

    @Override
    public void onStop() {
        a.holdUse(false);
    }
}

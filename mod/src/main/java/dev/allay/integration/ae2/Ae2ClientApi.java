package dev.allay.integration.ae2;

import static dev.allay.integration.Reflect.call;
import static dev.allay.integration.Reflect.get;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.api.ActionApi;
import dev.allay.api.Ctx;
import dev.allay.api.Lookup;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.bridge.Scope;
import dev.allay.integration.Reflect;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

/**
 * ae2.*: Applied Energistics 2 terminals for the local player. An ME terminal's contents are not menu slots: the
 * server streams them into a client-side list ("repo"), and the GUI asks for items with interaction packets. These
 * methods read that list and send the same packets the terminal screen sends, so the server checks everything as for
 * a human. Only registered when AE2 is loaded; every AE2 type is reached through reflection.
 */
public final class Ae2ClientApi {
    private Ae2ClientApi() {}

    private static final String TERMINAL_HELP = "Open a terminal first: action_use_block on an ME (crafting) terminal "
            + "with item 'empty' (a held wrench or network tool takes the click), or use a wireless terminal. ";

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("ae2.terminal")
                .need(RpcMethod.Need.CLIENT)
                .desc("What the ME network holds, read from the open AE2 terminal: id and amount of each stored key (fluid "
                        + "and other amounts in their own units, e.g. mB), and craftable=true when a pattern can make it. "
                        + "Most plentiful first. Store items with menu_store; take them with ae2_extract; autocraft with "
                        + "ae2_craft. " + TERMINAL_HELP)
                .params(Schema.object()
                        .opt("query", Schema.str(), "Only ids or names containing this (case-insensitive)")
                        .opt("craftable", Schema.bool(false), "Only what can be autocrafted")
                        .opt("names", Schema.bool(false), "Include display names")
                        .opt("limit", Schema.integer(1, 500, 50), "Max entries"))
                .actor()
                .handler(Ae2ClientApi::terminal));

        r.register(RpcMethod.<Ctx>builder("ae2.extract")
                .scope(Scope.ACT)
                .need(RpcMethod.Need.CLIENT)
                .desc("Take 'count' of an item out of the ME network into the inventory through the open terminal (like "
                        + "shift-clicking it there). Reports the inventory change, and short_by when the network had fewer "
                        + "or the inventory filled up. " + TERMINAL_HELP)
                .params(Schema.object()
                        .req("item", Schema.str(), "Item id (exact) or substring/#tag")
                        .opt("count", Schema.integer(1, 2304, 1), "How many"))
                .actor()
                .isLong()
                .handler(c -> ActionApi.start(c, new ExtractTask(c.actor(), c.p().str("item"), c.p().integer("count", 1, 1, 2304)), 20)));

        r.register(RpcMethod.<Ctx>builder("ae2.craft")
                .scope(Scope.ACT)
                .need(RpcMethod.Need.CLIENT)
                .desc("Autocraft 'count' of a craftable item (ae2_terminal craftable=true) through the open terminal: plans "
                        + "the job and starts it on a free crafting CPU, like the terminal's craft dialog with Start. "
                        + "Fails with missing_ingredients (and the plan's missing list) when the network lacks inputs, or "
                        + "with the network's reason (no CPU, ...). Results arrive in the network; poll ae2_terminal. "
                        + TERMINAL_HELP)
                .params(Schema.object()
                        .req("item", Schema.str(), "Item id (exact) or substring/#tag")
                        .opt("count", Schema.integer(1, 1_000_000, 1), "How many"))
                .actor()
                .isLong()
                .handler(c -> ActionApi.start(c, new CraftTask(c.actor(), c.p().str("item"), c.p().integer("count", 1, 1, 1_000_000)), 60)));
    }

    // --- reading the terminal ---------------------------------------------------------------------------------------

    private static AbstractContainerMenu terminal(Player p) {
        AbstractContainerMenu m = p.containerMenu;
        if (m == null || !Reflect.cls("appeng.menu.me.common.MEStorageMenu").isInstance(m)) {
            throw RpcException.failed("no_terminal", "no ME terminal is open. " + TERMINAL_HELP);
        }
        return m;
    }

    private static Collection<?> entries(AbstractContainerMenu menu) {
        Object repo = call(menu, "getClientRepo");
        if (repo == null) throw RpcException.failed("not_ready", "the terminal has not received the network contents yet: try again");
        return get(repo, "getAllEntries");
    }

    /** One terminal entry, unpacked from AE2's GridInventoryEntry. */
    record Entry(long serial, Object key, String id, String type, long amount, boolean craftable, int perUnit) {
        static Entry of(Object e) {
            Object key = call(e, "getWhat");
            String type = call(call(key, "getType"), "getId").toString();
            return new Entry(get(e, "getSerial"), key, call(key, "getId").toString(), type,
                    get(e, "getStoredAmount"), get(e, "isCraftable"), get(key, "getAmountPerUnit"));
        }

        boolean isItem() {
            return "ae2:i".equals(type) || Reflect.cls("appeng.api.stacks.AEItemKey").isInstance(key);
        }

        String name() {
            return ((net.minecraft.network.chat.Component) call(key, "getDisplayName")).getString();
        }

        ItemStack display() {
            return get(key, "wrapForDisplayOrFilter");
        }

        JsonObject toJson(boolean names) {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            if (names) o.addProperty("name", name());
            o.addProperty("amount", amount);
            if (!isItem()) {
                o.addProperty("type", type);
                if (perUnit == 1000) o.addProperty("unit", "mB");
            }
            if (craftable) o.addProperty("craftable", true);
            return o;
        }
    }

    static List<Entry> all(AbstractContainerMenu menu) {
        List<Entry> out = new ArrayList<>();
        for (Object e : entries(menu)) {
            Entry en = Entry.of(e);
            if (en.amount > 0 || en.craftable) out.add(en);
        }
        return out;
    }

    private static Object terminal(Ctx c) {
        Player p = c.actor().player();
        AbstractContainerMenu menu = terminal(p);
        String q = c.p().optStr("query");
        String ql = q == null ? null : q.toLowerCase(Locale.ROOT);
        boolean onlyCraftable = c.p().bool("craftable", false), names = c.p().bool("names", false);
        int limit = c.p().integer("limit", 50, 1, 500);
        List<Entry> list = new ArrayList<>();
        for (Entry e : all(menu)) {
            if (onlyCraftable && !e.craftable) continue;
            if (ql != null && !e.id.toLowerCase(Locale.ROOT).contains(ql) && !e.name().toLowerCase(Locale.ROOT).contains(ql)) continue;
            list.add(e);
        }
        list.sort(Comparator.comparingLong((Entry e) -> -e.amount).thenComparing(e -> e.id));
        JsonArray arr = new JsonArray();
        for (int i = 0; i < Math.min(limit, list.size()); i++) arr.add(list.get(i).toJson(names));
        JsonObject o = new JsonObject();
        o.addProperty("terminal", menu.getClass().getSimpleName());
        o.add("entries", arr);
        o.addProperty("matching", list.size());
        if (list.size() > limit) o.addProperty("more", list.size() - limit);
        Object jobs = Reflect.field(menu, "activeCraftingJobs");
        if (jobs instanceof Integer n && n > 0) o.addProperty("active_crafting_jobs", n);
        return o;
    }

    /** The entry an agent means: the exact id, else the one matching item (an error lists the candidates). */
    static Entry find(AbstractContainerMenu menu, String spec, boolean needCraftable) {
        List<Entry> all = all(menu);
        for (Entry e : all) if (e.id.equals(spec) && (!needCraftable || e.craftable)) return e;
        Predicate<ItemStack> match = Lookup.items(List.of(spec));
        List<Entry> hits = new ArrayList<>();
        for (Entry e : all) if ((!needCraftable || e.craftable) && match.test(e.display())) hits.add(e);
        if (hits.size() == 1) return hits.get(0);
        if (hits.isEmpty()) {
            throw RpcException.failed(needCraftable ? "not_craftable" : "not_stored", needCraftable
                    ? "nothing matching '" + spec + "' can be autocrafted on this network (no pattern for it)"
                    : "the network holds nothing matching '" + spec + "'");
        }
        hits.sort(Comparator.comparingLong((Entry e) -> -e.amount));
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < Math.min(8, hits.size()); i++) ids.append(i > 0 ? ", " : "").append(hits.get(i).id);
        throw RpcException.failed("ambiguous", "'" + spec + "' matches " + hits.size() + " entries: " + ids + "; pass the exact id");
    }

    static void interact(AbstractContainerMenu menu, long serial, String action) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object act = Enum.valueOf((Class) Reflect.cls("appeng.helpers.InventoryAction"), action);
        call(menu, "handleInteraction", serial, act);
    }

    static void send(String packetClass, Object... args) {
        try {
            Class<?> c = Reflect.cls(packetClass);
            CustomPacketPayload payload = null;
            for (var ctor : c.getConstructors()) {
                if (ctor.getParameterCount() == args.length) {
                    payload = (CustomPacketPayload) ctor.newInstance(args);
                    break;
                }
            }
            if (payload == null) throw new IllegalStateException("no constructor");
            PacketDistributor.sendToServer(payload);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot send " + packetClass + ": " + e, e);
        }
    }

    static void returnToParent() {
        try {
            Object pkt = Reflect.cls("appeng.core.network.serverbound.SwitchGuisPacket").getMethod("returnToParentMenu").invoke(null);
            PacketDistributor.sendToServer((CustomPacketPayload) pkt);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot return to the terminal: " + e, e);
        }
    }

    // --- extracting -------------------------------------------------------------------------------------------------

    /**
     * Whole stacks go straight to the inventory (SHIFT_CLICK); the rest is picked up one by one onto the cursor
     * (PICKUP_SINGLE) and then put down in a free inventory slot, once the server has filled the cursor.
     */
    static final class ExtractTask implements TaskRunner.Task {
        private final Actor a;
        private final String spec;
        private final int count;
        private int phase, phaseStart, rest, changedAt = -1;
        private String id = "";
        private Map<String, Integer> before = Map.of(), last = Map.of();
        private long stored;

        ExtractTask(Actor a, String spec, int count) {
            this.a = a;
            this.spec = spec;
            this.count = count;
        }

        @Override
        public String name() {
            return "ae2_extract";
        }

        @Override
        public @Nullable Object tick(int tick) {
            Player p = a.player();
            AbstractContainerMenu menu = terminal(p);
            switch (phase) {
                case 0 -> {
                    if (!menu.getCarried().isEmpty()) throw RpcException.failed("cursor_busy", "the cursor holds an item; put it down first");
                    Entry e = find(menu, spec, false);
                    if (!e.isItem()) throw RpcException.failed("not_an_item", e.id + " is a " + e.type + ", not an item: it needs a container");
                    id = e.id;
                    stored = e.amount;
                    int want = (int) Math.min(count, e.amount);
                    int max = Math.max(1, (int) get(e.key, "getMaxStackSize"));
                    before = Inv.counts(p);
                    for (int i = 0; i < want / max; i++) interact(menu, e.serial, "SHIFT_CLICK");
                    rest = want % max;
                    for (int i = 0; i < rest; i++) interact(menu, e.serial, "PICKUP_SINGLE");
                    phase = rest > 0 ? 1 : 2;
                    phaseStart = tick;
                    last = Inv.counts(p);
                    return null;
                }
                case 1 -> {
                    ItemStack carried = menu.getCarried();
                    if (carried.getCount() < rest && tick - phaseStart < 40) return null;
                    if (!carried.isEmpty()) {
                        int slot = freePlayerSlot(menu, carried);
                        if (slot >= 0) a.clickSlot(slot, 0, ClickType.PICKUP);
                        else interact(menu, 0, "PICKUP_OR_SET_DOWN"); // no room: back into the network
                    }
                    phase = 2;
                    phaseStart = tick;
                    return null;
                }
                default -> {
                    Map<String, Integer> now = Inv.counts(p);
                    if (!now.equals(last)) {
                        last = now;
                        changedAt = tick;
                        return null;
                    }
                    boolean settled = changedAt >= 0 ? tick - changedAt >= 3 : tick - phaseStart > 20;
                    if (!settled || !menu.getCarried().isEmpty() && tick - phaseStart < 40) return null;
                    JsonObject o = new JsonObject();
                    o.addProperty("item", id);
                    var diff = Inv.diff(before, now);
                    int got = diff.has(id) ? diff.get(id).getAsInt() : 0;
                    o.addProperty("extracted", got);
                    if (got < count) {
                        o.addProperty("short_by", count - got);
                        o.addProperty("note", stored < count ? "the network had only " + stored : "the inventory is full");
                    }
                    o.add("inventory_change", diff);
                    return o;
                }
            }
        }

        /** A player-inventory slot of the menu that can take the cursor: same item with room first, then empty. */
        private static int freePlayerSlot(AbstractContainerMenu menu, ItemStack carried) {
            int empty = -1;
            for (int i = 0; i < menu.slots.size(); i++) {
                Slot s = menu.getSlot(i);
                if (!(s.container instanceof net.minecraft.world.entity.player.Inventory) || s.getContainerSlot() >= 36) continue;
                ItemStack st = s.getItem();
                if (!st.isEmpty() && ItemStack.isSameItemSameComponents(st, carried) && st.getCount() + carried.getCount() <= st.getMaxStackSize()) return i;
                if (st.isEmpty() && empty < 0) empty = i;
            }
            return empty;
        }
    }

    // --- autocrafting -----------------------------------------------------------------------------------------------

    /** AUTO_CRAFT opens the amount dialog; confirming with autoStart plans the job and starts it when nothing is missing. */
    static final class CraftTask implements TaskRunner.Task {
        private final Actor a;
        private final String spec;
        private final int count;
        private int phase, phaseStart;
        private String id = "";
        private boolean sawConfirm;
        private int planAt = -1;

        CraftTask(Actor a, String spec, int count) {
            this.a = a;
            this.spec = spec;
            this.count = count;
        }

        @Override
        public String name() {
            return "ae2_craft";
        }

        @Override
        public String progress() {
            return switch (phase) {
                case 0 -> "starting";
                case 1 -> "waiting for the amount dialog";
                default -> "planning the job";
            };
        }

        private JsonObject started() {
            JsonObject o = new JsonObject();
            o.addProperty("started", true);
            o.addProperty("item", id);
            o.addProperty("count", count);
            o.addProperty("note", "the job runs on a crafting CPU; results go into the network (ae2_terminal)");
            return o;
        }

        private static boolean is(AbstractContainerMenu m, String cls) {
            return Reflect.cls(cls).isInstance(m);
        }

        @Override
        public @Nullable Object tick(int tick) {
            Player p = a.player();
            AbstractContainerMenu menu = p.containerMenu;
            switch (phase) {
                case 0 -> {
                    Entry e = find(terminal(p), spec, true);
                    id = e.id;
                    interact(menu, e.serial, "AUTO_CRAFT");
                    phase = 1;
                    phaseStart = tick;
                    return null;
                }
                case 1 -> {
                    if (!is(menu, "appeng.menu.me.crafting.CraftAmountMenu")) {
                        if (tick - phaseStart > 60) throw RpcException.failed("no_craft_dialog", "the craft amount dialog did not open");
                        return null;
                    }
                    send("appeng.core.network.serverbound.ConfirmAutoCraftPacket", count, false, true);
                    phase = 2;
                    phaseStart = tick;
                    return null;
                }
                default -> {
                    if (is(menu, "appeng.menu.me.crafting.CraftConfirmMenu")) {
                        sawConfirm = true;
                        Object plan = call(menu, "getPlan");
                        if (plan == null) { // still planning
                            if (tick - phaseStart > 600) {
                                returnToParent();
                                throw RpcException.failed("planning_timeout", "the job was still being planned after 30 s");
                            }
                            return null;
                        }
                        if ((boolean) get(plan, "isSimulation")) {
                            JsonObject missing = new JsonObject();
                            for (Object en : (List<?>) get(plan, "getEntries")) {
                                long miss = get(en, "getMissingAmount");
                                if (miss > 0) missing.addProperty(call(call(en, "getWhat"), "getId").toString(), miss);
                            }
                            returnToParent();
                            JsonObject data = new JsonObject();
                            data.add("missing", missing);
                            throw RpcException.failed("missing_ingredients", "cannot craft " + count + " " + id + ": missing " + missing, data);
                        }
                        if (Boolean.TRUE.equals(Reflect.field(menu, "noCPU"))) {
                            returnToParent();
                            throw RpcException.failed("no_cpu", "no crafting CPU is free (build crafting storage + a CPU multiblock)");
                        }
                        // A complete plan starts by itself (autoStart) and the terminal comes back; a refused start
                        // leaves the dialog open with the submit result's error code.
                        if (planAt < 0) planAt = tick;
                        Object sync = Reflect.field(menu, "submitError");
                        Object res = sync == null ? null : call(sync, "result");
                        if (res != null && !(boolean) get(res, "successful")) {
                            String code = String.valueOf(call(res, "errorCode")).toLowerCase(Locale.ROOT);
                            Object detail = call(res, "errorDetail");
                            returnToParent();
                            throw RpcException.failed(code, "the network refused the job: " + code
                                    + (detail != null ? " (" + detail + ")" : ""));
                        }
                        if (tick - planAt > 100) {
                            returnToParent();
                            if (res != null) return started();
                            throw RpcException.failed("not_started", "the plan is complete but the job did not start");
                        }
                        return null;
                    }
                    if (is(menu, "appeng.menu.me.common.MEStorageMenu") && (sawConfirm || tick - phaseStart > 20)) return started();
                    if (tick - phaseStart > 200) throw RpcException.failed("no_confirm", "the craft did not start (menu: " + menu.getClass().getSimpleName() + ")");
                    return null;
                }
            }
        }
    }
}

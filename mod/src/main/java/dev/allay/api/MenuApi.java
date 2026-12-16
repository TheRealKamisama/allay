package dev.allay.api;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.tasks.CraftTask;
import dev.allay.actor.tasks.MenuSettleTask;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.bridge.Scope;
import java.util.Comparator;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;

/** Generic menu (GUI) interaction by slot index: works for chests, furnaces and any modded machine container. */
public final class MenuApi {
    private MenuApi() {}

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("menu.get")
                .desc("Describe the open menu: type, slot sections (machine vs player inventory), non-empty slots, the item on "
                        + "the cursor and the menu's synced numbers (progress/energy). For a machine, \"machine\" has its energy, fluid and "
                        + "chemical tanks and progress (0..1) as its screen shows them. With no menu open, describes the inventory menu.")
                .params(Schema.object().opt("detail", Schema.bool(false), "Include player-inventory slots and item components"))
                .actor()
                .handler(c -> MenuInfo.describe(c.actor().player(), c.p().bool("detail", false))));

        r.register(RpcMethod.<Ctx>builder("menu.click")
                .scope(Scope.ACT)
                .desc("Raw click on a menu slot. type: pickup (button 0 = left, 1 = right), quick_move (shift-click), "
                        + "swap (button = hotbar 0-8), throw, clone, pickup_all, quick_craft. Slot -999 = outside (drop cursor).")
                .params(Schema.object()
                        .req("slot", Schema.integer(), "Menu slot index (see menu_get)")
                        .opt("button", Schema.integer(0, 40, 0), "Mouse button / hotbar index")
                        .opt("type", Schema.choice("pickup", "pickup", "quick_move", "swap", "throw", "clone", "pickup_all", "quick_craft"), "Click type"))
                .actor()
                .handler(MenuApi::click));

        r.register(RpcMethod.<Ctx>builder("menu.transfer")
                .scope(Scope.ACT)
                .desc("Move items between menu slots. Without 'to': shift-click (into the machine, or back to the inventory). "
                        + "With 'to': move the whole stack, or exactly 'count' items, onto that slot; says how many 'moved'. Fails when the "
                        + "slot does not take the item (slot_refused, or not_moved when only the server knew), is full (slot_full) "
                        + "or holds something else (slot_occupied).")
                .params(Schema.object()
                        .req("from", Schema.integer(), "Source slot")
                        .opt("to", Schema.integer(), "Destination slot")
                        .opt("count", Schema.integer(1, 64, 64), "How many items (with 'to')"))
                .actor()
                .handler(MenuApi::transfer));

        r.register(RpcMethod.<Ctx>builder("menu.take_all")
                .scope(Scope.ACT)
                .desc("Shift-click every item out of the open container (chest, machine output, strainer) into the inventory in "
                        + "one call; optionally only items matching 'items' specs (id, #tag or substring). Returns the "
                        + "inventory change and how many slots stayed full (inventory full).")
                .params(Schema.object()
                        .opt("items", Schema.array(Schema.str()), "Only take these items"))
                .actor()
                .handler(MenuApi::takeAll));

        r.register(RpcMethod.<Ctx>builder("menu.store")
                .scope(Scope.ACT)
                .desc("Shift-click every inventory stack matching 'items' (id, #tag or substring) into the open container "
                        + "(chest, barrel, machine) in one call. Returns how many items were stored, the inventory change, and "
                        + "left_in_inventory when not all fit. Hotbar slots are included.")
                .params(Schema.object()
                        .req("items", Schema.array(Schema.str()), "What to store, e.g. ['pebbles', '#c:raw_materials']"))
                .actor()
                .handler(MenuApi::store));

        r.register(RpcMethod.<Ctx>builder("menu.button")
                .scope(Scope.ACT)
                .desc("Press a menu button by id (enchanting table option 0-2, stonecutter recipe index, loom pattern ...). "
                        + "Mod GUIs with custom buttons may need screen_click on the client instead.")
                .params(Schema.object().req("id", Schema.integer(), "Button id"))
                .actor()
                .handler(c -> {
                    c.actor().menuButton(c.p().integer("id"));
                    return MenuInfo.describe(c.actor().player(), false);
                }));

        r.register(RpcMethod.<Ctx>builder("menu.close")
                .scope(Scope.ACT)
                .desc("Close the open menu/screen. A crafting grid's leftovers go back to the inventory; what does not fit "
                        + "is dropped on the ground, and listed as `dropped`.")
                .actor()
                .handler(c -> {
                    var p = c.actor().player();
                    var menu = p.containerMenu;
                    com.google.gson.JsonArray dropped = new com.google.gson.JsonArray();
                    int grid = menu instanceof net.minecraft.world.inventory.CraftingMenu ? 9
                            : menu instanceof net.minecraft.world.inventory.InventoryMenu ? 4 : 0;
                    if (grid > 0) {
                        // Approximate (each stack checked alone): enough to warn that something will hit the ground.
                        int free = 0;
                        for (int i = 0; i < 36; i++) if (p.getInventory().items.get(i).isEmpty()) free++;
                        for (int i = 1; i <= grid && i < menu.slots.size(); i++) {
                            var st = menu.getSlot(i).getItem();
                            if (st.isEmpty() || dev.allay.actor.Inv.fitsWithoutNewSlot(p, st)) continue;
                            if (free > 0) free--;
                            else dropped.add(Ser.id(st));
                        }
                    }
                    c.actor().closeMenu();
                    JsonObject o = Json.obj("closed", true);
                    if (!dropped.isEmpty()) {
                        o.add("dropped", dropped);
                        o.addProperty("note", "the inventory was full: these grid items were dropped at your feet");
                    }
                    return o;
                }));

        r.register(RpcMethod.<Ctx>builder("menu.craft")
                .scope(Scope.ACT)
                .desc("Craft a crafting-table recipe `times` times in the open crafting table (or the 2x2 inventory grid if no "
                        + "menu is open). Give `item` (picks a recipe you can afford) or an exact `recipe` id. Results go to the inventory.")
                .params(Schema.object()
                        .opt("item", Schema.str(), "Item to craft")
                        .opt("recipe", Schema.str(), "Exact recipe id")
                        .opt("times", Schema.integer(1, 64, 1), "Number of crafts"))
                .actor()
                .isLong()
                .handler(MenuApi::craft));
    }

    static Object click(Ctx c) {
        Actor a = c.actor();
        String type = c.p().str("type", "pickup").toUpperCase(Locale.ROOT);
        ClickType ct;
        try {
            ct = ClickType.valueOf(type);
        } catch (IllegalArgumentException e) {
            throw RpcException.invalidParams("bad click type " + type);
        }
        a.clickSlot(c.p().integer("slot"), c.p().integer("button", 0), ct);
        return MenuInfo.describe(a.player(), false);
    }

    static Object transfer(Ctx c) {
        Actor a = c.actor();
        Player p = a.player();
        AbstractContainerMenu menu = p.containerMenu;
        int from = c.p().integer("from");
        if (from < 0 || from >= menu.slots.size()) throw RpcException.invalidParams("bad 'from' slot");
        if (menu.getSlot(from).getItem().isEmpty()) throw RpcException.failed("empty_slot", "slot " + from + " is empty");
        if (!menu.getCarried().isEmpty()) throw RpcException.failed("cursor_busy", "the cursor holds an item; put it somewhere first (menu_click)");
        if (!c.p().has("to")) {
            // Shift-click: some menus move only on the server, so report once its answer has arrived.
            ItemStack item = menu.getSlot(from).getItem().copy();
            return ActionApi.start(c, new MenuSettleTask(a, "menu_transfer", () -> a.clickSlot(from, 0, ClickType.QUICK_MOVE), () -> {
                JsonObject o = MenuInfo.describe(p, false);
                int moved = item.getCount() - (p.containerMenu == menu ? matching(menu.getSlot(from).getItem(), item) : 0);
                o.addProperty("moved", Math.max(0, moved));
                if (moved <= 0) o.addProperty("note", "nothing moved: the other side is full or does not take " + Ser.id(item));
                return o;
            }), 15);
        } else {
            return transferTo(c, a, p, menu, from, c.p().integer("to"), c.p().integer("count", 64, 1, 64));
        }
    }

    private static Object transferTo(Ctx c, Actor a, Player p, AbstractContainerMenu menu, int from, int to, int count) {
        if (to < 0 || to >= menu.slots.size()) throw RpcException.invalidParams("bad 'to' slot");
        if (to == from) throw RpcException.invalidParams("'from' and 'to' are the same slot");
        var src = menu.getSlot(from);
        var dst = menu.getSlot(to);
        ItemStack item = src.getItem().copy(), there = dst.getItem().copy();
        JsonObject d = Json.obj("slot", to, "item", Ser.id(item));
        if (!dst.mayPlace(item)) {
            throw RpcException.failed("slot_refused", "slot " + to + " does not accept " + Ser.id(item)
                    + "; menu_transfer without 'to' lets the menu pick the slot", d);
        }
        boolean same = ItemStack.isSameItemSameComponents(there, item);
        if (same && there.getCount() >= dst.getMaxStackSize(item)) {
            throw RpcException.failed("slot_full", "slot " + to + " is full (" + there.getCount() + " " + Ser.id(there) + ")", d);
        }
        if (!there.isEmpty() && !same && count < item.getCount()) {
            d.addProperty("holds", Ser.id(there));
            throw RpcException.failed("slot_occupied", "slot " + to + " holds " + Ser.id(there) + ": empty it first, or move the whole "
                    + "stack to swap the two", d);
        }
        int had = item.getCount();
        // Putting a rest back is a click on the source: not on an output slot, where a click takes the next result.
        boolean returns = src.mayPlace(item);
        Runnable clicks = () -> {
            a.clickSlot(from, 0, ClickType.PICKUP);
            if (count >= menu.getCarried().getCount()) a.clickSlot(to, 0, ClickType.PICKUP);
            else for (int i = 0; i < count; i++) a.clickSlot(to, 1, ClickType.PICKUP);
            // On a client an empty cursor is a guess: when the server refuses the placement it still holds the stack there,
            // and this click puts it back. When it accepted, the click on the now empty slot does nothing.
            if (!menu.getCarried().isEmpty() || (a.isClientSide() && returns)) a.clickSlot(from, 0, ClickType.PICKUP);
        };
        return ActionApi.start(c, new MenuSettleTask(a, "menu_transfer", clicks, () -> {
            if (p.containerMenu != menu) throw RpcException.failed("menu_closed", "the menu closed during the transfer");
            int left = matching(src.getItem(), item) + matching(menu.getCarried(), item);
            int moved = had - left, gained = matching(dst.getItem(), item) - matching(there, item);
            if (moved <= 0) {
                throw RpcException.failed("not_moved", "the server refused it: slot " + to + " did not take any " + Ser.id(item)
                        + ", which is back where it was; menu_transfer without 'to' lets the menu pick the slot", d);
            }
            JsonObject o = MenuInfo.describe(p, false);
            o.addProperty("moved", moved);
            if (gained <= 0) o.addProperty("note", "slot " + to + " does not show the items: the machine may have used them already");
            else if (moved < Math.min(count, had)) o.addProperty("note", "slot " + to + " took only " + moved);
            return o;
        }), 15);
    }

    private static int matching(ItemStack st, ItemStack like) {
        return ItemStack.isSameItemSameComponents(st, like) ? st.getCount() : 0;
    }

    static Object store(Ctx c) {
        Actor a = c.actor();
        Player p = a.player();
        AbstractContainerMenu menu = p.containerMenu;
        if (menu == p.inventoryMenu) throw RpcException.failed("no_menu", "no container is open; open one with action_use_block");
        if (!menu.getCarried().isEmpty()) throw RpcException.failed("cursor_busy", "the cursor holds an item; put it somewhere first (menu_click)");
        var want = Lookup.items(c.p().strings("items"));
        var before = dev.allay.actor.Inv.counts(p);
        java.util.List<Integer> clicked = new java.util.ArrayList<>();
        Runnable clicks = () -> {
            for (int i = 0; i < menu.slots.size(); i++) {
                var slot = menu.getSlot(i);
                if (!(slot.container instanceof net.minecraft.world.entity.player.Inventory) || !slot.hasItem() || !want.test(slot.getItem())) continue;
                clicked.add(i);
                a.clickSlot(i, 0, ClickType.QUICK_MOVE);
            }
        };
        return ActionApi.start(c, new MenuSettleTask(a, "menu_store", clicks, () -> {
            // Judge by the inventory, not the clicked slots: a shift-click the container refuses can still move the
            // stack between the main inventory and the hotbar.
            JsonObject diff = dev.allay.actor.Inv.diff(before, dev.allay.actor.Inv.counts(p));
            int stored = 0, left = 0;
            for (var e : diff.entrySet()) if (e.getValue().getAsInt() < 0) stored -= e.getValue().getAsInt();
            for (ItemStack st : p.getInventory().items) if (!st.isEmpty() && want.test(st)) left += st.getCount();
            JsonObject o = new JsonObject();
            o.addProperty("stored", stored);
            if (left > 0) {
                o.addProperty("left_in_inventory", left);
                o.addProperty("note", stored == 0 ? "the container is full or does not accept these items"
                        : "the container took only part (full, or it limits what each slot holds)");
            }
            o.add("inventory_change", diff);
            return o;
        }), 10);
    }

    static Object takeAll(Ctx c) {
        Actor a = c.actor();
        Player p = a.player();
        AbstractContainerMenu menu = p.containerMenu;
        if (menu == p.inventoryMenu) throw RpcException.failed("no_menu", "no container is open; open one with action_use_block");
        if (!menu.getCarried().isEmpty()) throw RpcException.failed("cursor_busy", "the cursor holds an item; put it somewhere first (menu_click)");
        java.util.function.Predicate<net.minecraft.world.item.ItemStack> want = c.p().has("items")
                ? Lookup.items(c.p().strings("items")) : st -> true;
        var before = dev.allay.actor.Inv.counts(p);
        java.util.List<Integer> clicked = new java.util.ArrayList<>();
        Runnable clicks = () -> {
            for (int i = 0; i < menu.slots.size(); i++) {
                var slot = menu.getSlot(i);
                // Container slots only; never a crafting result (shift-clicking one crafts).
                if (slot.container instanceof net.minecraft.world.entity.player.Inventory
                        || slot instanceof net.minecraft.world.inventory.ResultSlot || !slot.hasItem() || !want.test(slot.getItem())) continue;
                clicked.add(i);
                a.clickSlot(i, 0, ClickType.QUICK_MOVE);
            }
        };
        return ActionApi.start(c, new MenuSettleTask(a, "menu_take_all", clicks, () -> {
            int left = 0;
            for (int i : clicked) if (i < menu.slots.size() && menu.getSlot(i).hasItem() && want.test(menu.getSlot(i).getItem())) left++;
            JsonObject o = new JsonObject();
            o.addProperty("slots_emptied", clicked.size() - left);
            if (left > 0) o.addProperty("slots_left", left);
            o.add("inventory_change", dev.allay.actor.Inv.diff(before, dev.allay.actor.Inv.counts(p)));
            if (left > 0) o.addProperty("note", "the inventory is full");
            return o;
        }), 10);
    }

    @SuppressWarnings("unchecked")
    /** How many of the recipe's ingredients have some matching item in the inventory (quantities ignored). */
    private static int covered(Player p, CraftingRecipe r) {
        int n = 0;
        for (var ing : r.getIngredients()) {
            if (ing.isEmpty()) continue;
            for (net.minecraft.world.item.ItemStack st : p.getInventory().items) {
                if (!st.isEmpty() && ing.test(st)) {
                    n++;
                    break;
                }
            }
        }
        return n;
    }

    static Object craft(Ctx c) {
        Actor a = c.actor();
        var rm = a.level().getRecipeManager();
        RecipeHolder<CraftingRecipe> holder;
        if (c.p().has("recipe")) {
            var h = rm.byKey(Lookup.rl(c.p().str("recipe"))).orElseThrow(() -> RpcException.invalidParams("unknown recipe"));
            if (!(h.value() instanceof CraftingRecipe)) throw RpcException.invalidParams("not a crafting-table recipe; use the machine's menu instead");
            holder = (RecipeHolder<CraftingRecipe>) h;
        } else if (c.p().has("item")) {
            Item item = Lookup.item(c.p().str("item"));
            Player p = a.player();
            boolean table = p.containerMenu instanceof CraftingMenu;
            String ns = BuiltInRegistries.ITEM.getKey(item).getNamespace();
            Optional<RecipeHolder<CraftingRecipe>> best = rm.getAllRecipesFor(RecipeType.CRAFTING).stream()
                    .filter(h -> h.value().getResultItem(a.level().registryAccess()).is(item))
                    .filter(h -> table || h.value().canCraftInDimensions(2, 2))
                    // Craftable now first (damaged tools count: the recipe book's check skips them); then the item's own
                    // mod's recipe, since another mod's recipe can share a pattern with a third mod's and lose in the grid
                    // (foodcraft's 8 iron -> IE plates vs Quark's iron plate block); otherwise the recipe whose
                    // ingredients the inventory covers best, so a failure names what is really missing. A recipe the grid
                    // overrides with another (RecipeApi.shadowedBy) ranks below one that is not.
                    .max(Comparator.<RecipeHolder<CraftingRecipe>>comparingInt(
                                    h -> dev.allay.actor.tasks.CraftTask.missingFor(p, h.value()).isEmpty() ? 1 : 0)
                            .thenComparingInt(h -> RecipeApi.shadowedBy(h, a.level()) == null ? 1 : 0)
                            .thenComparingInt(h -> h.id().getNamespace().equals(ns) ? 1 : 0)
                            .thenComparingInt(h -> covered(p, h.value())));
            holder = best.orElseThrow(() -> RpcException.failed("no_recipe",
                    "no crafting recipe for " + BuiltInRegistries.ITEM.getKey(item) + (table ? "" : " that fits 2x2 (open a crafting table)")));
        } else {
            throw RpcException.invalidParams("give item or recipe");
        }
        return ActionApi.start(c, new CraftTask(a, holder, c.p().integer("times", 1, 1, 64)), 60);
    }
}

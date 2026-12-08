package dev.allay.actor.tasks;

import com.google.gson.JsonObject;
import dev.allay.actor.Actor;
import dev.allay.actor.Inv;
import dev.allay.actor.TaskRunner;
import dev.allay.api.Ser;
import dev.allay.bridge.RpcException;
import java.util.List;
import java.util.Map;
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/**
 * Crafts a crafting-table recipe {@code times} times in the open crafting grid (the 2x2 inventory grid when no
 * menu is open). Uses the recipe book when the recipe is unlocked, otherwise fills the grid with normal slot
 * clicks, which works for any recipe on any server.
 */
public final class CraftTask implements TaskRunner.Task {
    private final Actor a;
    private final RecipeHolder<CraftingRecipe> recipe;
    private final int times;
    private int fillRetryUntil;
    private boolean polymorphSelected, polymorphRetried;
    private int settleStart;
    private int stableSince;
    private Map<String, Integer> lastCounts = Map.of();
    private int done;
    private int step;
    private int waitUntil;
    private Map<String, Integer> before = Map.of();

    public CraftTask(Actor a, RecipeHolder<CraftingRecipe> recipe, int times) {
        this.a = a;
        this.recipe = recipe;
        this.times = times;
    }

    @Override
    public String name() {
        return "craft";
    }

    @Override
    public String progress() {
        return done + "/" + times + " crafted";
    }

    @Override
    public @Nullable Object tick(int tick) {
        Player p = a.player();
        AbstractContainerMenu menu = p.containerMenu;
        int gw, gh;
        if (menu instanceof CraftingMenu) {
            gw = 3;
            gh = 3;
        } else if (menu instanceof InventoryMenu) {
            gw = 2;
            gh = 2;
        } else {
            throw RpcException.failed("no_crafting_menu", "open a crafting table first (action_use_block on it), or close other menus for 2x2 crafting");
        }
        if (!recipe.value().canCraftInDimensions(gw, gh)) {
            throw RpcException.failed("grid_too_small", "this recipe needs a 3x3 crafting table");
        }
        gridSize = gw * gh;
        // The menu's last change: waits below end after QUIET ticks without one, not at a fixed deadline, because a
        // lagging server can answer many seconds after the client predicted a burst of crafts.
        int h = menuHash(menu);
        if (h != lastHash) {
            lastHash = h;
            changedAt = tick;
        }
        if (tick < waitUntil) return null;
        if (step == 2) {
            // Leftovers in the grid go back to the inventory, as when a player closes the table.
            if (!gridCleared) {
                gridCleared = true;
                for (int i = 1; i <= gw * gh; i++) if (menu.getSlot(i).hasItem()) a.clickSlot(i, 0, ClickType.QUICK_MOVE);
                if (!menu.getCarried().isEmpty()) {
                    int dst = depositSlot(menu, menu.getCarried());
                    if (dst >= 0) a.clickSlot(dst, 0, ClickType.PICKUP);
                }
            }
            // Let the server's inventory updates arrive: report once the counts stop changing.
            Map<String, Integer> now = Inv.counts(p);
            if (!now.equals(lastCounts)) {
                lastCounts = now;
                stableSince = tick;
            }
            if (tick - stableSince < 3 && tick - settleStart < 20) return null;
            // A lagging server's slot updates can show the cleared grid full again for a while: wait for the last word.
            boolean gridFull = false;
            for (int i = 1; i <= gw * gh; i++) gridFull |= menu.getSlot(i).hasItem();
            if (gridFull && tick - changedAt < QUIET && tick - settleStart < 1200) return null;
            return result();
        }
        if (step == 0) {
            if (done == 0) before = withGrid(p);
            if (done >= times) return settle(tick);
            // Some packs' recipe-book fill puts several crafts' worth in the grid; the inventory alone then looks short.
            // While the grid still shows this recipe's result, take it again without refilling.
            ItemStack shown = menu.getSlot(0).getItem();
            ItemStack want = recipe.value().getResultItem(a.level().registryAccess());
            if (done > 0 && !shown.isEmpty() && !want.isEmpty() && ItemStack.isSameItem(shown, want)) {
                step = 1;
                return null;
            }
            // What a craft left in the grid (a tool it gives back, like the Engineer's Hammer) goes back to the inventory
            // first, so the next fill can use it.
            if (!leftoversMoved) {
                leftoversMoved = true;
                boolean any = false;
                for (int i = 1; i <= gw * gh; i++) {
                    if (menu.getSlot(i).hasItem()) {
                        a.clickSlot(i, 0, ClickType.QUICK_MOVE);
                        any = true;
                    }
                }
                if (any) {
                    waitUntil = tick + 2;
                    return null;
                }
            }
            for (int i = 1; i <= gw * gh; i++) {
                if (menu.getSlot(i).hasItem()) {
                    // A lagging server's slot updates can undo the client's predicted move for a moment: wait for it.
                    if (tick - changedAt < QUIET) return null;
                    ItemStack left = menu.getSlot(i).getItem();
                    if (done == 0) throw RpcException.failed("grid_occupied", Ser.id(left) + " is in the crafting grid and "
                            + "could not go back to the inventory" + (Inv.fits(p, left) ? "" : " (it is full)"));
                    JsonObject short_ = missing(p);
                    stopNote = "stopped after " + done + " of " + times + ": " + Ser.id(left) + " stays in the grid"
                            + (Inv.fits(p, left) ? " (it did not move back to the inventory)" : " (the inventory is full)")
                            + (short_.isEmpty() ? "" : "; also out of ingredients, missing " + short_);
                    return settle(tick);
                }
            }
            // With Polymorph the server crafts the player's chosen recipe among those with the same pattern: choose ours.
            if (!polymorphSelected) polymorphSelected = dev.allay.integration.polymorph.Polymorph.select(p, recipe.id());
            if (!fill(p, menu, gw)) {
                if (done == 0) {
                    JsonObject missing = missing(p);
                    throw RpcException.failed("missing_ingredients", "not enough ingredients for " + recipe.id()
                            + (missing.isEmpty() ? "" : "; missing " + missing), missingDetail(missing));
                }
                // The client's inventory may lag the last craft by a few ticks: look again before stopping short.
                // A lagging server can take a second or more to send it.
                if (fillRetryUntil == 0) fillRetryUntil = tick;
                if (tick - Math.max(fillRetryUntil, changedAt) < QUIET) return null;
                JsonObject missing = missing(p);
                stopNote = "stopped after " + done + " of " + times + (missing.isEmpty()
                        ? ": the grid could not be filled again" : ": out of ingredients, missing " + missing);
                return settle(tick);
            }
            fillRetryUntil = 0;
            leftoversMoved = false;
            step = 1;
            waitUntil = tick + 2;
            return null;
        }
        // step 1: take the result, once the client shows the recipe's own output. While ingredients go in one by one
        // the server sends interim results (two planks of a crafting table make a pressure plate) that arrive late.
        Slot out = menu.getSlot(0);
        ItemStack expected = recipe.value().getResultItem(a.level().registryAccess());
        if (out.getItem().isEmpty() || (!expected.isEmpty() && !ItemStack.isSameItem(out.getItem(), expected))) {
            // A lagging server can take a second to answer the fill.
            if (tick > waitUntil + 30 && tick - changedAt >= QUIET) {
                ItemStack other = out.getItem();
                if (!other.isEmpty() && polymorphSelected && !polymorphRetried) {
                    // The selection may have reached the server after the fill: choose again and give it time.
                    polymorphRetried = true;
                    dev.allay.integration.polymorph.Polymorph.select(p, recipe.id());
                    changedAt = tick;
                    return null;
                }
                if (!other.isEmpty()) {
                    // Another recipe with the same pattern wins in the grid (Quark's iron plate block over IE's plates).
                    for (int i = 1; i <= gw * gh; i++) if (menu.getSlot(i).hasItem()) a.clickSlot(i, 0, ClickType.QUICK_MOVE);
                    throw RpcException.failed("recipe_conflict", "the grid makes " + Ser.id(other) + " instead of "
                            + Ser.id(expected) + ": another recipe with the same pattern takes precedence (or this one wants other "
                            + "ingredients, such as Quark's mixed-wood recipes wanting more than one kind of wood). Crafted " + done
                            + " before this; the ingredients went back to the inventory. Use another recipe (recipes_for, "
                            + "then menu_craft recipe=<id>).", dev.allay.bridge.Json.obj("makes", Ser.id(other), "crafted", done));
                }
                if (done == 0) throw RpcException.failed("no_result", "the grid did not produce " + recipe.id());
                stopNote = "stopped after " + done + " of " + times + ": the grid did not produce the result again";
                return settle(tick);
            }
            return null;
        }
        if (!Inv.fits(p, out.getItem())) {
            // A shift-click with no room does nothing, and the ingredients would sit in the grid: put them back.
            for (int i = 1; i <= gw * gh; i++) if (menu.getSlot(i).hasItem()) a.clickSlot(i, 0, ClickType.QUICK_MOVE);
            if (done == 0) throw RpcException.failed("inventory_full", "no room in the inventory for " + Ser.id(out.getItem())
                    + "; free a slot (store or drop items) and craft again");
            stopNote = "stopped after " + done + " of " + times + ": no room in the inventory for " + Ser.id(out.getItem());
            return settle(tick);
        }
        // One plain click crafts exactly once. A shift-click crafts as long as the grid allows, and some packs' recipe
        // book fill puts whole stacks in the grid, so "craft 1" would use up everything.
        a.clickSlot(0, 0, ClickType.PICKUP);
        int dst = depositSlot(menu, menu.getCarried());
        if (dst >= 0) a.clickSlot(dst, 0, ClickType.PICKUP);
        done++;
        step = 0;
        waitUntil = tick + 1;
        return null;
    }

    /** Places one craft's worth of ingredients. Returns false if something is missing. */
    private boolean fill(Player p, AbstractContainerMenu menu, int gridW) {
        // Recipe book path: quick and server-validated, but only for unlocked recipes.
        // Bots unlock recipes on demand (they have no progression to protect); real players keep their own book.
        if (p instanceof ServerPlayer sp && p instanceof dev.allay.server.bot.AllayBot && !sp.getRecipeBook().contains(recipe)) {
            sp.awardRecipes(List.of(recipe));
        }
        boolean known = a.knowsRecipe(recipe);
        if (known && hasIngredients(p)) {
            a.placeRecipe(recipe, false);
            return true;
        }
        // The recipe book (StackedContents) ignores damaged items, such as a hammer that has crafted once: fill by hand
        // whenever the inventory still holds everything.
        if (!missing(p).isEmpty()) return false;
        // Manual path: pick up a stack, right-click one item into the grid cell, put the rest back.
        NonNullList<Ingredient> ings = recipe.value().getIngredients();
        int rw = recipe.value() instanceof ShapedRecipe s ? s.getWidth() : gridW;
        for (int i = 0; i < ings.size(); i++) {
            Ingredient ing = ings.get(i);
            if (ing.isEmpty()) continue;
            int gridSlot = 1 + (i / rw) * gridW + (i % rw);
            int src = findSource(menu, ing);
            if (src < 0) return false;
            a.clickSlot(src, 0, ClickType.PICKUP);
            a.clickSlot(gridSlot, 1, ClickType.PICKUP);
            a.clickSlot(src, 0, ClickType.PICKUP);
        }
        return true;
    }

    /** What one craft still lacks: {item id (an example, for tags): count}. Greedy, so a hint rather than an exact answer. */
    private JsonObject missing(Player p) {
        return missingFor(p, recipe.value());
    }

    /** What one craft of {@code r} lacks; empty when the inventory covers it (damaged tools included). */
    public static JsonObject missingFor(Player p, CraftingRecipe r) {
        java.util.List<ItemStack> pool = new java.util.ArrayList<>();
        for (ItemStack st : p.getInventory().items) if (!st.isEmpty()) pool.add(st.copy());
        Map<String, Integer> lack = new java.util.LinkedHashMap<>();
        for (Ingredient ing : r.getIngredients()) {
            if (ing.isEmpty()) continue;
            ItemStack use = null;
            for (ItemStack st : pool) {
                if (!st.isEmpty() && ing.test(st)) {
                    use = st;
                    break;
                }
            }
            if (use != null) {
                use.shrink(1);
                continue;
            }
            ItemStack[] options = ing.getItems();
            String name = options.length == 0 ? "?" : Ser.id(options[0]) + (options.length > 1 ? " (or similar)" : "");
            lack.merge(name, 1, Integer::sum);
        }
        JsonObject o = new JsonObject();
        lack.forEach(o::addProperty);
        return o;
    }

    private static JsonObject missingDetail(JsonObject missing) {
        JsonObject o = new JsonObject();
        o.add("missing", missing);
        return o;
    }

    private boolean hasIngredients(Player p) {
        var contents = new net.minecraft.world.entity.player.StackedContents();
        p.getInventory().fillStackedContents(contents);
        return contents.canCraft(recipe.value(), null);
    }

    /** A player-inventory slot that takes the cursor stack: same item with room first, then an empty one. */
    private static int depositSlot(AbstractContainerMenu menu, ItemStack carried) {
        if (carried.isEmpty()) return -1;
        int empty = -1;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (!(s.container instanceof Inventory) || s.getContainerSlot() >= 36) continue;
            ItemStack st = s.getItem();
            if (st.isEmpty()) {
                if (empty < 0) empty = i;
            } else if (ItemStack.isSameItemSameComponents(st, carried) && st.getCount() + carried.getCount() <= st.getMaxStackSize()) {
                return i;
            }
        }
        return empty;
    }

    private static int findSource(AbstractContainerMenu menu, Ingredient ing) {
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (s.container instanceof Inventory && !s.getItem().isEmpty() && ing.test(s.getItem())) return i;
        }
        return -1;
    }

    private @Nullable Object settle(int tick) {
        step = 2;
        waitUntil = tick + 2;
        settleStart = tick;
        stableSince = tick;
        return null;
    }

    private boolean gridCleared;
    private @Nullable String stopNote;
    private boolean leftoversMoved;
    private static final int QUIET = 40;
    private int lastHash, changedAt;

    private static int menuHash(AbstractContainerMenu menu) {
        int h = 1;
        for (Slot sl : menu.slots) h = h * 31 + ItemStack.hashItemAndComponents(sl.getItem()) * 7 + sl.getItem().getCount();
        return h * 31 + menu.getCarried().getCount();
    }
    private int gridSize = 4;

    /** Inventory counts plus what sits in the crafting grid of the open menu (not its result slot). */
    private Map<String, Integer> withGrid(Player p) {
        Map<String, Integer> m = new java.util.HashMap<>(Inv.counts(p));
        AbstractContainerMenu menu = p.containerMenu;
        if (menu instanceof CraftingMenu || menu instanceof InventoryMenu) {
            for (int i = 1; i <= gridSize && i < menu.slots.size(); i++) {
                ItemStack st = menu.getSlot(i).getItem();
                if (!st.isEmpty()) m.merge(Ser.id(st), st.getCount(), Integer::sum);
            }
        }
        return m;
    }

    private JsonObject result() {
        JsonObject o = new JsonObject();
        o.addProperty("crafted", done);
        o.addProperty("recipe", recipe.id().toString());
        // Items still in the grid are the player's (closing the menu returns them): not counted as used.
        o.add("inventory_change", Inv.diff(before, withGrid(a.player())));
        if (stopNote != null) o.addProperty("note", stopNote);
        AbstractContainerMenu menu = a.player().containerMenu;
        if (menu instanceof CraftingMenu || menu instanceof InventoryMenu) {
            com.google.gson.JsonArray left = new com.google.gson.JsonArray();
            for (int i = 1; i <= gridSize && i < menu.slots.size(); i++) {
                ItemStack st = menu.getSlot(i).getItem();
                if (!st.isEmpty()) left.add(Ser.id(st));
            }
            if (!left.isEmpty()) {
                o.add("left_in_grid", left);
                o.addProperty("grid_note", "still in the grid when the task ended (a lagging server may not have moved "
                        + "them yet, or the inventory is full): menu_close returns them to the inventory, and drops what does "
                        + "not fit");
            }
        }
        return o;
    }
}

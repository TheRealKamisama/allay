package dev.allay.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.function.Function;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/** Generic description of whatever menu (GUI) is open: works for any mod's container. */
public final class MenuInfo {
    private MenuInfo() {}

    /** Client sets this to report the screen title (servers don't know it). */
    public static volatile @Nullable Function<Player, String> titleProvider;

    public static JsonObject describe(Player p, boolean detail) {
        AbstractContainerMenu menu = p.containerMenu;
        JsonObject o = new JsonObject();
        boolean open = menu != p.inventoryMenu;
        o.addProperty("open", open);
        o.addProperty("container_id", menu.containerId);
        o.addProperty("type", typeId(menu));
        o.addProperty("class", menu.getClass().getSimpleName());
        Function<Player, String> tp = titleProvider;
        if (tp != null) {
            try {
                String t = tp.apply(p);
                if (t != null) o.addProperty("title", t);
            } catch (RuntimeException ignored) {
                // no screen
            }
        }

        // Contiguous slot ranges per backing container: tells the agent where "the machine" vs "my inventory" is.
        JsonArray sections = new JsonArray();
        Container cur = null;
        int start = 0;
        for (int i = 0; i <= menu.slots.size(); i++) {
            Container c = i < menu.slots.size() ? menu.slots.get(i).container : null;
            if (i == menu.slots.size() || c != cur) {
                if (cur != null) {
                    JsonObject s = new JsonObject();
                    s.addProperty("owner", cur instanceof Inventory ? "player" : "block_or_menu");
                    s.addProperty("first_slot", start);
                    s.addProperty("last_slot", i - 1);
                    sections.add(s);
                }
                cur = c;
                start = i;
            }
        }
        o.add("sections", sections);

        var adapter = dev.allay.adapters.Adapters.forMenu(typeId(menu));
        JsonArray slots = new JsonArray();
        int emptyMachine = 0;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            boolean player = s.container instanceof Inventory;
            ItemStack st = s.getItem();
            if (st.isEmpty()) {
                if (!player) emptyMachine++;
                continue;
            }
            if (player && !detail && open) continue;
            JsonObject so = Ser.item(st, detail, p.level().registryAccess());
            so.addProperty("slot", i);
            if (player) so.addProperty("inv_index", s.getContainerSlot());
            String kind = s.getClass().getSimpleName();
            String role = adapter != null && !player ? dev.allay.adapters.Adapters.slotRole(adapter, i) : null;
            if (role != null) so.addProperty("role", role);
            else if (kind.contains("Result") || kind.contains("Output")) so.addProperty("kind", "output");
            slots.add(so);
        }
        o.add("slots", slots);
        if (open) o.addProperty("empty_menu_slots", emptyMachine);
        if (!menu.getCarried().isEmpty()) o.add("carried", Ser.item(menu.getCarried(), false, null));

        JsonArray data = new JsonArray();
        int[] values = new int[menu.dataSlots.size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = menu.dataSlots.get(i).get();
            data.add(values[i]);
        }
        if (adapter != null) {
            o.addProperty("adapter", adapter.id());
            if (!adapter.notes().isEmpty()) o.addProperty("notes", adapter.notes());
            JsonObject named = dev.allay.adapters.Adapters.labelData(adapter, values);
            if (!named.isEmpty()) o.add("values", named);
        } else if (!data.isEmpty()) {
            o.add("data", data);
            o.addProperty("data_note", "Synced integers of this menu (progress, fuel, energy ...). Meaning is mod-specific; watch how they change.");
        }
        return o;
    }

    public static String typeId(AbstractContainerMenu menu) {
        try {
            var key = BuiltInRegistries.MENU.getKey(menu.getType());
            return key == null ? "unknown" : key.toString();
        } catch (UnsupportedOperationException e) {
            return "minecraft:inventory"; // InventoryMenu has no registered type
        }
    }
}

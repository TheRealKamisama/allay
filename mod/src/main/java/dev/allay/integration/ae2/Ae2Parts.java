package dev.allay.integration.ae2;

import com.google.gson.JsonObject;
import dev.allay.integration.Reflect;
import java.lang.reflect.Method;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jetbrains.annotations.Nullable;

/**
 * The parts on an AE2 cable bus, by face: one block can hold a cable plus a terminal, a bus or a pattern provider on
 * each side, and clicking the wrong face opens nothing. Reflection only (AE2's public API), common side. Only touched
 * when AE2 is loaded.
 */
public final class Ae2Parts {
    private static @Nullable Class<?> host;
    private static @Nullable Method getPart, getPartItem;

    private Ae2Parts() {}

    /** {"cable": "ae2:fluix_glass_cable", "south": "ae2:crafting_terminal", ...}, or null if this is no part host. */
    public static @Nullable JsonObject parts(@Nullable BlockEntity be) {
        if (be == null) return null;
        try {
            if (host == null) {
                host = Reflect.cls("appeng.api.parts.IPartHost");
                getPart = host.getMethod("getPart", Direction.class);
                getPartItem = Reflect.cls("appeng.api.parts.IPart").getMethod("getPartItem");
            }
            if (!host.isInstance(be)) return null;
            JsonObject o = new JsonObject();
            put(o, "cable", getPart.invoke(be, (Object) null));
            for (Direction d : Direction.values()) put(o, d.getName(), getPart.invoke(be, d));
            return o.isEmpty() ? null : o;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static void put(JsonObject o, String key, @Nullable Object part) throws ReflectiveOperationException {
        if (part == null) return;
        Object item = getPartItem.invoke(part);
        if (item instanceof net.minecraft.world.level.ItemLike il) {
            Item i = il.asItem();
            o.addProperty(key, BuiltInRegistries.ITEM.getKey(i).toString());
        }
    }
}

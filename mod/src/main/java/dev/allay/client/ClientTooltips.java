package dev.allay.client;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;

/**
 * Full client tooltips, including lines mods add only on the client, and the extra lines many tech mods show only
 * while Shift is held ("Hold [Shift] for details"): those are collected by forcing {@code Screen.hasShiftDown()}.
 */
public final class ClientTooltips {
    /** Read by ScreenModifierMixin; only true on the render thread while collecting. */
    public static boolean forceShift;

    private ClientTooltips() {}

    private static List<String> collect(ItemStack stack, TooltipFlag flag) {
        Minecraft mc = Minecraft.getInstance();
        List<String> out = new ArrayList<>();
        for (Component c : stack.getTooltipLines(Item.TooltipContext.of(mc.level), mc.player, flag)) out.add(c.getString());
        return out;
    }

    public static List<String> lines(ItemStack stack, boolean advanced) {
        TooltipFlag flag = advanced ? TooltipFlag.Default.ADVANCED : TooltipFlag.Default.NORMAL;
        List<String> normal = collect(stack, flag);
        List<String> shifted;
        forceShift = true;
        try {
            shifted = collect(stack, flag);
        } catch (RuntimeException e) {
            shifted = normal;
        } finally {
            forceShift = false;
        }
        if (shifted.equals(normal)) return normal;
        // Shift usually replaces a "Hold [Shift]" hint with details: keep everything, without duplicates.
        Set<String> merged = new LinkedHashSet<>(normal);
        List<String> out = new ArrayList<>(normal);
        out.add("[with Shift held:]");
        for (String l : shifted) if (merged.add(l)) out.add(l);
        return out;
    }
}

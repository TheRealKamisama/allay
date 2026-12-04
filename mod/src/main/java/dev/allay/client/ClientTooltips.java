package dev.allay.client;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;

/** Full client tooltips, including lines mods add only on the client. */
public final class ClientTooltips {
    private ClientTooltips() {}

    public static List<String> lines(ItemStack stack, boolean advanced) {
        Minecraft mc = Minecraft.getInstance();
        TooltipFlag flag = advanced ? TooltipFlag.Default.ADVANCED : TooltipFlag.Default.NORMAL;
        List<String> out = new ArrayList<>();
        for (Component c : stack.getTooltipLines(Item.TooltipContext.of(mc.level), mc.player, flag)) out.add(c.getString());
        return out;
    }
}

package dev.allay.mixin.client;

import dev.allay.client.TextCapture;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTextTooltip;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Feeds every string the GUI draws into {@link TextCapture} (the other drawString overloads all end here). */
@Mixin(GuiGraphics.class)
public abstract class GuiGraphicsMixin {
    @Inject(method = "drawString(Lnet/minecraft/client/gui/Font;Ljava/lang/String;FFIZ)I", at = @At("HEAD"))
    private void allaymcp$captureString(Font font, String text, float x, float y, int color, boolean shadow, CallbackInfoReturnable<Integer> cir) {
        if (TextCapture.enabled && text != null) TextCapture.text(text, x, y, ((GuiGraphics) (Object) this).pose().last().pose());
    }

    @Inject(method = "drawString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;FFIZ)I", at = @At("HEAD"))
    private void allaymcp$captureSequence(Font font, FormattedCharSequence text, float x, float y, int color, boolean shadow, CallbackInfoReturnable<Integer> cir) {
        if (TextCapture.enabled) TextCapture.text(text, x, y, ((GuiGraphics) (Object) this).pose().last().pose());
    }

    @Inject(method = "renderTooltipInternal", at = @At("HEAD"))
    private void allaymcp$captureTooltip(Font font, List<ClientTooltipComponent> components, int mouseX, int mouseY, ClientTooltipPositioner positioner, CallbackInfo ci) {
        if (!TextCapture.enabled) return;
        for (ClientTooltipComponent c : components) {
            if (c instanceof ClientTextTooltip t) TextCapture.tooltipLine(t.text);
        }
    }
}

package dev.allay.mixin.client;

import dev.allay.client.TextCapture;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Marks the screen-rendering part of a frame for {@link TextCapture}. */
@Mixin(Screen.class)
public abstract class ScreenMixin {
    @Inject(method = "renderWithTooltip", at = @At("HEAD"))
    private void allaymcp$begin(GuiGraphics g, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        TextCapture.begin(TextCapture.Channel.SCREEN);
    }

    @Inject(method = "renderWithTooltip", at = @At("RETURN"))
    private void allaymcp$end(GuiGraphics g, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        TextCapture.end(TextCapture.Channel.SCREEN);
    }
}

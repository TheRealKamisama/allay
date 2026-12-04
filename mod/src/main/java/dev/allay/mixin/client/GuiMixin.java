package dev.allay.mixin.client;

import dev.allay.client.TextCapture;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Marks the HUD-rendering part of a frame (vanilla and mod overlays) for {@link TextCapture}. */
@Mixin(Gui.class)
public abstract class GuiMixin {
    @Inject(method = "render", at = @At("HEAD"))
    private void allaymcp$begin(GuiGraphics g, DeltaTracker delta, CallbackInfo ci) {
        TextCapture.begin(TextCapture.Channel.HUD);
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void allaymcp$end(GuiGraphics g, DeltaTracker delta, CallbackInfo ci) {
        TextCapture.end(TextCapture.Channel.HUD);
    }
}

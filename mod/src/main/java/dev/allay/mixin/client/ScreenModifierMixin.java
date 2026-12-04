package dev.allay.mixin.client;

import dev.allay.client.ClientTooltips;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Lets item.info read "hold Shift" tooltip details without a real key press. */
@Mixin(Screen.class)
public abstract class ScreenModifierMixin {
    @Inject(method = "hasShiftDown", at = @At("HEAD"), cancellable = true)
    private static void allaymcp$forceShift(CallbackInfoReturnable<Boolean> cir) {
        if (ClientTooltips.forceShift) cir.setReturnValue(true);
    }
}

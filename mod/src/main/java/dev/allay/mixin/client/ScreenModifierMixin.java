package dev.allay.mixin.client;

import dev.allay.client.ForcedModifiers;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Synthetic modifier keys: see {@link ForcedModifiers}. */
@Mixin(Screen.class)
public abstract class ScreenModifierMixin {
    @Inject(method = "hasShiftDown", at = @At("HEAD"), cancellable = true)
    private static void allaymcp$forceShift(CallbackInfoReturnable<Boolean> cir) {
        if (ForcedModifiers.shift) cir.setReturnValue(true);
    }

    @Inject(method = "hasControlDown", at = @At("HEAD"), cancellable = true)
    private static void allaymcp$forceCtrl(CallbackInfoReturnable<Boolean> cir) {
        if (ForcedModifiers.ctrl) cir.setReturnValue(true);
    }

    @Inject(method = "hasAltDown", at = @At("HEAD"), cancellable = true)
    private static void allaymcp$forceAlt(CallbackInfoReturnable<Boolean> cir) {
        if (ForcedModifiers.alt) cir.setReturnValue(true);
    }
}

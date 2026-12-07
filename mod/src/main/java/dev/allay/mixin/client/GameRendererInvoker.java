package dev.allay.mixin.client;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The field of view the last frame was rendered with (sprinting and potions change it), to map screenshot pixels to rays. */
@Mixin(GameRenderer.class)
public interface GameRendererInvoker {
    @Invoker("getFov")
    double allay$getFov(Camera camera, float partialTick, boolean useFovSetting);
}

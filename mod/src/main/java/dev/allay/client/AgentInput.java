package dev.allay.client;

import net.minecraft.client.player.Input;

/** Replaces the keyboard as the player's movement input while the agent is steering. */
final class AgentInput extends Input {
    float forward;
    float strafe;
    boolean jump;
    boolean sneak;

    @Override
    public void tick(boolean isSneaking, float sneakingSpeedMultiplier) {
        this.up = forward > 0;
        this.down = forward < 0;
        this.left = strafe > 0;
        this.right = strafe < 0;
        this.forwardImpulse = forward;
        this.leftImpulse = strafe;
        this.jumping = jump;
        this.shiftKeyDown = sneak;
        if (isSneaking) {
            this.leftImpulse *= sneakingSpeedMultiplier;
            this.forwardImpulse *= sneakingSpeedMultiplier;
        }
    }
}

package dev.allay.actor;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

/**
 * Something the agent controls: the local player (client), a tunnelled real player, or a server-side bot.
 * Implementations translate intents into the right mechanism for their side (packets on the client, direct
 * game-mode calls on the server) so method handlers stay side-agnostic.
 */
public interface Actor {
    String name();

    Player player();

    default Level level() {
        return player().level();
    }

    boolean isClientSide();

    /** Long-running tasks (movement, mining, building) for this actor. */
    TaskRunner tasks();
}

package dev.allay.actor;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Something the agent controls: the local player (client), a real player through the tunnel/singleplayer, or a
 * server-side bot. Implementations translate intents into the right mechanism for their side (packets on the
 * client, direct game-mode calls on the server), so tasks and method handlers stay side-agnostic.
 *
 * <p>All methods must be called on the actor's game thread.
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

    // ---- movement --------------------------------------------------------------------------------------------

    /** Whether {@link #move} works (false for real players controlled from the server side). */
    boolean canMove();

    /** Movement intent, re-applied every tick until changed. forward/strafe in [-1, 1]. */
    void move(float forward, float strafe, boolean jump, boolean sneak, boolean sprint);

    default void stopMoving() {
        move(0, 0, false, false, false);
    }

    void setRotation(float yaw, float pitch);

    default void lookAt(Vec3 target) {
        Player p = player();
        Vec3 d = target.subtract(p.getEyePosition());
        double horiz = Math.sqrt(d.x * d.x + d.z * d.z);
        float yaw = (float) (Mth.atan2(d.z, d.x) * (180F / Math.PI)) - 90F;
        float pitch = (float) -(Mth.atan2(d.y, horiz) * (180F / Math.PI));
        setRotation(Mth.wrapDegrees(yaw), Mth.clamp(pitch, -90F, 90F));
    }

    // ---- blocks and items -----------------------------------------------------------------------------------

    /** Starts breaking; returns false if the game refused (protected area, adventure mode ...). */
    boolean startBreaking(BlockPos pos, Direction face);

    /** Advances breaking by one tick. Returns true once the block is gone. */
    boolean continueBreaking(BlockPos pos, Direction face);

    void stopBreaking();

    /** Progress of the current break (normally 0..1; negative when the held item cannot break it), NaN if unknown. */
    default float breakProgress() {
        return Float.NaN;
    }

    InteractionResult useItemOn(InteractionHand hand, BlockHitResult hit);

    InteractionResult useItem(InteractionHand hand);

    /** Hold/release "use" (eating, drawing a bow, charging items). */
    void holdUse(boolean down);

    void attack(Entity target);

    InteractionResult interact(Entity target, InteractionHand hand);

    void swing(InteractionHand hand);

    void selectHotbar(int slot);

    boolean dropSelected(boolean fullStack);

    /** Holds a key binding (by id) for some ticks, for mods that shoot or cast with a key. False where there are no keys. */
    default boolean pressKey(String id, int ticks) {
        return false;
    }

    /** Whether a person is moving this player right now, so that nothing should take over by itself. */
    default boolean personSteering() {
        return false;
    }

    // ---- menus ----------------------------------------------------------------------------------------------

    /** A click in the currently open menu (the player inventory when nothing else is open). */
    void clickSlot(int slot, int button, ClickType type);

    void menuButton(int buttonId);

    void closeMenu();

    /** Ask the game to fill the open crafting grid from the recipe book (server validates ingredients). */
    void placeRecipe(RecipeHolder<?> recipe, boolean all);

    /** Whether the recipe is unlocked in this player's recipe book (required by {@link #placeRecipe}). */
    boolean knowsRecipe(RecipeHolder<?> recipe);

    /** Title of a GUI screen the actor has open (client only; bots have none), or null. */
    default @org.jetbrains.annotations.Nullable String openScreen() {
        return null;
    }

    /**
     * Ticks until the server's answer to something sent now can be here. 0 where actions run on the server itself; on a
     * client, what its menus show right after a click is only a prediction until then.
     */
    default int serverAnswerTicks() {
        return 0;
    }

    /** Lets go of the ground and flies (only where the game already allows it), or stops flying. False if not allowed. */
    default boolean setFlying(boolean flying) {
        Player p = player();
        if (flying && !p.mayFly()) return false;
        if (p.getAbilities().flying != flying) {
            p.getAbilities().flying = flying;
            p.onUpdateAbilities();
        }
        return true;
    }

    // ---- chat -----------------------------------------------------------------------------------------------

    void chat(String text);

    void command(String command);

    /** A private message to one player (/msg). Allowed even when general commands are disabled. */
    default void whisper(String to, String text) {
        command("msg " + to + " " + text);
    }

    /** What other players said to this actor, or null where nothing is recorded (an admin-driven real player). */
    default @org.jetbrains.annotations.Nullable ChatInbox inbox() {
        return null;
    }
}

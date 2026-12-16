package dev.allay.client;

import dev.allay.actor.Actor;
import dev.allay.actor.TaskRunner;
import dev.allay.bridge.RpcException;
import dev.allay.config.AllayConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.phys.BlockHitResult;

/**
 * The local player. Every action goes through {@link MultiPlayerGameMode} / the packet listener, i.e. exactly the
 * packets a human produces, so server-side validation (reach, anti-cheat) applies unchanged.
 *
 * <p>The LocalPlayer object is replaced on respawn and dimension change, so it is looked up on every use; the
 * task runner survives those swaps.
 */
public final class ClientActor implements Actor {
    public static final ClientActor INSTANCE = new ClientActor();
    private final TaskRunner tasks = new TaskRunner(this::playerOrNull);
    private final AgentInput input = new AgentInput();

    private ClientActor() {}

    private static Minecraft mc() {
        return Minecraft.getInstance();
    }

    private static MultiPlayerGameMode gm() {
        MultiPlayerGameMode g = mc().gameMode;
        if (g == null) throw RpcException.unavailable("not in a world");
        return g;
    }

    @Override
    public String name() {
        return player().getGameProfile().getName();
    }

    private @org.jetbrains.annotations.Nullable LocalPlayer playerOrNull() {
        return mc().player;
    }

    @Override
    public LocalPlayer player() {
        LocalPlayer p = mc().player;
        if (p == null) throw RpcException.unavailable("no player (join a world first)");
        return p;
    }

    public boolean present() {
        return mc().player != null;
    }

    @Override
    public boolean isClientSide() {
        return true;
    }

    @Override
    public TaskRunner tasks() {
        return tasks;
    }

    // ---- movement --------------------------------------------------------------------------------------------

    @Override
    public boolean canMove() {
        return true;
    }

    @Override
    public void move(float forward, float strafe, boolean jump, boolean sneak, boolean sprint) {
        LocalPlayer p = player();
        boolean idle = forward == 0 && strafe == 0 && !jump && !sneak;
        if (idle) {
            // Hand control back to the keyboard.
            if (p.input instanceof AgentInput) p.input = new KeyboardInput(mc().options);
            p.setSprinting(false);
            return;
        }
        input.forward = forward;
        input.strafe = strafe;
        input.jump = jump;
        input.sneak = sneak;
        if (p.input != input) p.input = input;
        p.setSprinting(sprint && forward > 0);
    }

    /**
     * Called each tick while no task runs. An idle player sinks in water and drowns while the agent thinks (it happened
     * in play-testing), so tread water like a person would: hold jump to float at the surface. Never while a person
     * is pressing movement keys.
     */
    void idleTick() {
        LocalPlayer p = player();
        if (p == null || !p.isInWater() || p.onGround() || p.getAbilities().flying) {
            if (treading) {
                treading = false;
                move(0, 0, false, false, false);
            }
            return;
        }
        var o = mc().options;
        if (o.keyUp.isDown() || o.keyDown.isDown() || o.keyLeft.isDown() || o.keyRight.isDown() || o.keyJump.isDown() || o.keyShift.isDown()) return;
        treading = true;
        move(0, 0, true, false, false);
    }

    private boolean treading;

    @Override
    public void setRotation(float yaw, float pitch) {
        LocalPlayer p = player();
        p.setYRot(yaw);
        p.setXRot(pitch);
        p.setYHeadRot(yaw);
    }

    // ---- blocks and items -----------------------------------------------------------------------------------

    @Override
    public boolean startBreaking(BlockPos pos, Direction face) {
        syncSelection();
        return gm().startDestroyBlock(pos, face);
    }

    @Override
    public boolean continueBreaking(BlockPos pos, Direction face) {
        if (player().level().getBlockState(pos).isAir()) return true;
        gm().continueDestroyBlock(pos, face);
        player().swing(InteractionHand.MAIN_HAND);
        return player().level().getBlockState(pos).isAir();
    }

    @Override
    public float breakProgress() {
        return ((dev.allay.mixin.client.MultiPlayerGameModeAccessor) gm()).allay$destroyProgress();
    }

    @Override
    public void stopBreaking() {
        gm().stopDestroyBlock();
    }

    @Override
    public InteractionResult useItemOn(InteractionHand hand, BlockHitResult hit) {
        syncSelection();
        InteractionResult r = gm().useItemOn(player(), hand, hit);
        if (r.shouldSwing()) player().swing(hand);
        return r;
    }

    @Override
    public InteractionResult useItem(InteractionHand hand) {
        syncSelection();
        InteractionResult r = gm().useItem(player(), hand);
        if (r.shouldSwing()) player().swing(hand);
        return r;
    }

    @Override
    public void holdUse(boolean down) {
        mc().options.keyUse.setDown(down);
        if (!down && player().isUsingItem()) gm().releaseUsingItem(player());
    }

    @Override
    public void attack(Entity target) {
        syncSelection();
        gm().attack(player(), target);
        player().swing(InteractionHand.MAIN_HAND);
    }

    @Override
    public InteractionResult interact(Entity target, InteractionHand hand) {
        syncSelection();
        return gm().interact(player(), target, hand);
    }

    @Override
    public void swing(InteractionHand hand) {
        player().swing(hand);
    }

    @Override
    public void selectHotbar(int slot) {
        player().getInventory().selected = slot;
        player().connection.send(new ServerboundSetCarriedItemPacket(slot));
        syncedFor = player();
        syncedSlot = slot;
    }

    private @org.jetbrains.annotations.Nullable LocalPlayer syncedFor;
    private int syncedSlot = -1;

    /**
     * Tells the server which hotbar slot is selected before the hand is used. Vanilla re-sends it only when its own
     * cached slot changes, and right after joining a world the server can still hold another slot (seen in a modpack:
     * the client showed slot 0, the server used slot 8 and a network tool answered the click).
     */
    private void syncSelection() {
        LocalPlayer p = player();
        int s = p.getInventory().selected;
        if (p != syncedFor || s != syncedSlot) {
            p.connection.send(new ServerboundSetCarriedItemPacket(s));
            syncedFor = p;
            syncedSlot = s;
        }
    }

    @Override
    public boolean dropSelected(boolean fullStack) {
        return player().drop(fullStack);
    }

    @Override
    public boolean pressKey(String id, int ticks) {
        ScreenApi.press(id, ticks);
        return true;
    }

    @Override
    public boolean personSteering() {
        var o = mc().options;
        return mc().screen == null && (o.keyUp.isDown() || o.keyDown.isDown() || o.keyLeft.isDown() || o.keyRight.isDown() || o.keyAttack.isDown());
    }

    // ---- menus ----------------------------------------------------------------------------------------------

    @Override
    public void clickSlot(int slot, int button, ClickType type) {
        LocalPlayer p = player();
        var menu = p.containerMenu;
        if (slot != -999 && (slot < 0 || slot >= menu.slots.size())) throw RpcException.invalidParams("slot " + slot + " out of range 0.." + (menu.slots.size() - 1));
        gm().handleInventoryMouseClick(menu.containerId, slot, button, type, p);
    }

    @Override
    public void menuButton(int buttonId) {
        gm().handleInventoryButtonClick(player().containerMenu.containerId, buttonId);
    }

    @Override
    public void closeMenu() {
        LocalPlayer p = player();
        if (p.containerMenu != p.inventoryMenu) p.closeContainer();
        else if (mc().screen != null) mc().setScreen(null);
    }

    @Override
    public void placeRecipe(RecipeHolder<?> recipe, boolean all) {
        gm().handlePlaceRecipe(player().containerMenu.containerId, recipe, all);
    }

    @Override
    public int serverAnswerTicks() {
        // The tab list's latency: the server's average over its keep-alives, so a fresh spike is not in it yet.
        var conn = mc().getConnection();
        var info = conn == null ? null : conn.getPlayerInfo(player().getUUID());
        return info == null ? 0 : net.minecraft.util.Mth.clamp((int) Math.ceil(info.getLatency() / 50.0), 0, 60);
    }

    @Override
    public @org.jetbrains.annotations.Nullable String openScreen() {
        var screen = net.minecraft.client.Minecraft.getInstance().screen;
        if (screen == null) return null;
        String t = screen.getTitle().getString();
        return t.isBlank() ? screen.getClass().getSimpleName() : t;
    }

    @Override
    public boolean knowsRecipe(RecipeHolder<?> recipe) {
        return player().getRecipeBook().contains(recipe);
    }

    // ---- chat -----------------------------------------------------------------------------------------------

    @Override
    public void chat(String text) {
        player().connection.sendChat(text);
    }

    /** Chat seen by the local player, classified for the agent (fed by ClientEvents). */
    static final dev.allay.actor.ChatInbox INBOX = new dev.allay.actor.ChatInbox(new dev.allay.actor.ChatInbox.Settings() {
        public java.util.List<? extends String> trusted() { return AllayConfig.CLIENT_CHAT_TRUSTED.get(); }
        public java.util.List<? extends String> ignored() { return AllayConfig.CLIENT_CHAT_IGNORED.get(); }
        public java.util.List<? extends String> callNames() { return AllayConfig.CLIENT_CHAT_CALL_NAMES.get(); }
    });

    @Override
    public dev.allay.actor.ChatInbox inbox() {
        return INBOX;
    }

    @Override
    public void whisper(String to, String text) {
        player().connection.sendCommand("msg " + to + " " + text);
    }

    @Override
    public void command(String command) {
        if (!AllayConfig.CLIENT_ALLOW_COMMANDS.get()) throw RpcException.unavailable("commands are disabled in the Allay client config");
        player().connection.sendCommand(command.startsWith("/") ? command.substring(1) : command);
    }
}

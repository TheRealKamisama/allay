package dev.allay.server;

import dev.allay.actor.Actor;
import dev.allay.actor.TaskRunner;
import dev.allay.bridge.RpcException;
import dev.allay.server.bot.AllayBot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.recipebook.ServerPlaceRecipe;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.RecipeBookMenu;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.jetbrains.annotations.Nullable;

/**
 * Actor backed by a server-side player: a bot, or a real player acting through the tunnel/singleplayer. Actions
 * call the server game mode directly, so they are as authoritative as the server itself; reach and fairness are
 * enforced by the tasks/handlers that call them.
 */
public class ServerPlayerActor implements Actor {
    protected ServerPlayer player;
    private final TaskRunner tasks = new TaskRunner(this::playerOrNull);
    private @Nullable BlockPos breaking;
    private float breakProgress;

    public ServerPlayerActor(ServerPlayer player) {
        this.player = player;
        dev.allay.combat.Combat.of(this);
        tasks.setListener((type, data) -> {
            data.addProperty("actor", name());
            ServerBridge b = ServerBridge.get();
            if (b != null) b.broadcast(type, data);
            ServerTunnel.sendTo(this.player.getUUID(), type, data);
        });
    }

    @Override
    public String name() {
        return player.getGameProfile().getName();
    }

    private @Nullable ServerPlayer playerOrNull() {
        return player;
    }

    @Override
    public ServerPlayer player() {
        return player;
    }

    @Override
    public boolean isClientSide() {
        return false;
    }

    @Override
    public TaskRunner tasks() {
        return tasks;
    }

    /** Follows the player object across respawns. */
    public void rebind(ServerPlayer p) {
        tasks.cancel("player respawned");
        breaking = null;
        player = p;
    }

    /** Whether this actor is an Allay bot (as opposed to a real connected player). */
    public boolean isBot() {
        return player instanceof AllayBot;
    }

    // ---- movement --------------------------------------------------------------------------------------------

    @Override
    public boolean canMove() {
        return player instanceof AllayBot;
    }

    @Override
    public void move(float forward, float strafe, boolean jump, boolean sneak, boolean sprint) {
        if (player instanceof AllayBot bot) {
            bot.setIntent(forward, strafe, jump, sneak, sprint);
        } else if (forward != 0 || strafe != 0 || jump) {
            throw RpcException.unavailable("a real player's movement is controlled by their client; use the client bridge");
        }
    }

    @Override
    public void setRotation(float yaw, float pitch) {
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.setYHeadRot(yaw);
        player.setYBodyRot(yaw);
    }

    // ---- blocks and items -----------------------------------------------------------------------------------

    @Override
    public boolean startBreaking(BlockPos pos, Direction face) {
        if (!player.mayInteract(player.level(), pos) || player.blockActionRestricted(player.level(), pos, player.gameMode.getGameModeForPlayer())) {
            return false;
        }
        breaking = pos.immutable();
        breakProgress = 0;
        if (player.isCreative()) return player.gameMode.destroyBlock(pos) || true;
        return true;
    }

    @Override
    public boolean continueBreaking(BlockPos pos, Direction face) {
        BlockState st = player.level().getBlockState(pos);
        if (st.isAir()) {
            stopBreaking();
            return true;
        }
        if (breaking == null || !breaking.equals(pos)) startBreaking(pos, face);
        breakProgress += st.getDestroyProgress(player, player.level(), pos);
        swing(InteractionHand.MAIN_HAND);
        if (breakProgress >= 1f) {
            boolean ok = player.gameMode.destroyBlock(pos);
            player.level().destroyBlockProgress(player.getId(), pos, -1);
            breaking = null;
            return ok || player.level().getBlockState(pos).isAir();
        }
        player.level().destroyBlockProgress(player.getId(), pos, (int) (breakProgress * 10f));
        return false;
    }

    @Override
    public float breakProgress() {
        return breaking == null ? 0 : breakProgress;
    }

    @Override
    public void stopBreaking() {
        if (breaking != null) player.level().destroyBlockProgress(player.getId(), breaking, -1);
        breaking = null;
        breakProgress = 0;
    }

    @Override
    public InteractionResult useItemOn(InteractionHand hand, BlockHitResult hit) {
        player.resetLastActionTime();
        InteractionResult r = player.gameMode.useItemOn(player, player.level(), player.getItemInHand(hand), hand, hit);
        if (r.shouldSwing()) player.swing(hand, true);
        return r;
    }

    @Override
    public InteractionResult useItem(InteractionHand hand) {
        InteractionResult r = player.gameMode.useItem(player, player.level(), player.getItemInHand(hand), hand);
        if (r.shouldSwing()) player.swing(hand, true);
        return r;
    }

    @Override
    public void holdUse(boolean down) {
        if (!down && player.isUsingItem()) player.releaseUsingItem();
    }

    @Override
    public void attack(Entity target) {
        player.attack(target);
        player.swing(InteractionHand.MAIN_HAND, true);
        player.resetAttackStrengthTicker();
    }

    @Override
    public InteractionResult interact(Entity target, InteractionHand hand) {
        return player.interactOn(target, hand);
    }

    @Override
    public void swing(InteractionHand hand) {
        player.swing(hand, true);
    }

    @Override
    public void selectHotbar(int slot) {
        player.getInventory().selected = slot;
    }

    @Override
    public boolean dropSelected(boolean fullStack) {
        return player.drop(fullStack);
    }

    // ---- menus ----------------------------------------------------------------------------------------------

    @Override
    public void clickSlot(int slot, int button, ClickType type) {
        var menu = player.containerMenu;
        if (slot != -999 && (slot < 0 || slot >= menu.slots.size())) throw RpcException.invalidParams("slot " + slot + " out of range 0.." + (menu.slots.size() - 1));
        menu.clicked(slot, button, type, player);
        menu.broadcastChanges();
    }

    @Override
    public void menuButton(int buttonId) {
        if (player.containerMenu.clickMenuButton(player, buttonId)) player.containerMenu.broadcastChanges();
        else throw RpcException.failed("menu_button_rejected", "the menu ignored button " + buttonId);
    }

    @Override
    public void closeMenu() {
        player.closeContainer();
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void placeRecipe(RecipeHolder<?> recipe, boolean all) {
        if (!(player.containerMenu instanceof RecipeBookMenu<?, ?> menu)) {
            throw RpcException.failed("no_crafting_menu", "the open menu has no crafting grid");
        }
        new ServerPlaceRecipe(menu).recipeClicked(player, (RecipeHolder) recipe, all);
    }

    @Override
    public boolean knowsRecipe(RecipeHolder<?> recipe) {
        return player.getRecipeBook().contains(recipe);
    }

    // ---- chat -----------------------------------------------------------------------------------------------

    @Override
    public void chat(String text) {
        player.server.getPlayerList().broadcastSystemMessage(Component.literal("<" + name() + "> " + text), false);
    }

    @Override
    public @org.jetbrains.annotations.Nullable dev.allay.actor.ChatInbox inbox() {
        return player instanceof AllayBot ? AllayBot.inbox(player.getUUID()) : null;
    }

    @Override
    public void command(String command) {
        String c = command.startsWith("/") ? command.substring(1) : command;
        player.server.getCommands().performPrefixedCommand(player.createCommandSourceStack(), c);
    }
}

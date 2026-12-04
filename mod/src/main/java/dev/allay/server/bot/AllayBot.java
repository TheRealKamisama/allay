package dev.allay.server.bot;

import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * A server-side player driven by an agent. It is a real {@link ServerPlayer} in the player list (so mods treat
 * it like a player, chunks load around it, other players see it) but nobody is connected: its physics run from
 * {@link #tick()} and its inputs come from the actor layer.
 */
public final class AllayBot extends ServerPlayer {
    public AllayBot(MinecraftServer server, ServerLevel level, GameProfile profile) {
        super(server, level, profile, ClientInformation.createDefault());
    }

    private float forward;
    private float strafe;
    private boolean jump;
    private boolean sneak;
    private boolean sprint;

    /** Movement intent applied before every physics step. */
    public void setIntent(float forward, float strafe, boolean jump, boolean sneak, boolean sprint) {
        this.forward = forward;
        this.strafe = strafe;
        this.jump = jump;
        this.sneak = sneak;
        this.sprint = sprint;
    }

    @Override
    public void tick() {
        super.tick(); // game mode (block breaking), container sync, ...
        if (isRemoved()) return;
        zza = forward;
        xxa = strafe;
        setJumping(jump);
        setShiftKeyDown(sneak);
        setSprinting(sprint && forward > 0 && getFoodData().getFoodLevel() > 6);
        // A real client would send movement packets that make the server run doTick(); do it ourselves.
        connection.resetPosition();
        doTick();
        serverLevel().getChunkSource().move(this);
        autoRespawn();
    }

    private int deadTicks;

    /** Called after the physics step: respawns a dead bot like a client pressing "Respawn". */
    void autoRespawn() {
        if (!isDeadOrDying()) {
            deadTicks = 0;
            return;
        }
        if (++deadTicks == 20 && connection != null) {
            connection.player = server.getPlayerList().respawn(this, false, RemovalReason.KILLED);
        }
    }

    /** Show all skin layers to other players (a client would send this in its settings). */
    public void showAllSkinLayers() {
        entityData.set(DATA_PLAYER_MODE_CUSTOMISATION, (byte) 0x7f);
    }

    @Override
    public boolean isFakePlayer() {
        // Not a FakePlayer: mods should treat bots as regular players (protections, ownership, quests ...).
        return false;
    }
}

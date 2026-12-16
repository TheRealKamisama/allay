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
        if (getAbilities().flying) {
            // What a client does in LocalPlayer.aiStep: jump rises, sneak sinks, touching the ground ends the flight.
            int dir = (jump ? 1 : 0) - (sneak ? 1 : 0);
            if (dir != 0) setDeltaMovement(getDeltaMovement().add(0, dir * getAbilities().getFlyingSpeed() * 3.0F, 0));
        }
        doTick();
        if (getAbilities().flying && onGround()) {
            getAbilities().flying = false;
            onUpdateAbilities();
        }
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

    // ---- chat -----------------------------------------------------------------------------------------------

    private static final dev.allay.actor.ChatInbox.Settings CHAT_SETTINGS = new dev.allay.actor.ChatInbox.Settings() {
        public java.util.List<? extends String> trusted() { return dev.allay.config.AllayConfig.BOT_CHAT_TRUSTED.get(); }
        public java.util.List<? extends String> ignored() { return dev.allay.config.AllayConfig.BOT_CHAT_IGNORED.get(); }
        public java.util.List<? extends String> callNames() { return dev.allay.config.AllayConfig.BOT_CHAT_CALL_NAMES.get(); }
    };
    /** Per bot, kept across respawns (which replace the player object). */
    private static final java.util.Map<java.util.UUID, dev.allay.actor.ChatInbox> INBOXES = new java.util.concurrent.ConcurrentHashMap<>();

    public static dev.allay.actor.ChatInbox inbox(java.util.UUID id) {
        return INBOXES.computeIfAbsent(id, k -> new dev.allay.actor.ChatInbox(CHAT_SETTINGS));
    }

    public static void forget(java.util.UUID id) {
        INBOXES.remove(id);
    }

    @Override
    public void sendChatMessage(net.minecraft.network.chat.OutgoingChatMessage message, boolean filtered,
            net.minecraft.network.chat.ChatType.Bound bound) {
        super.sendChatMessage(message, filtered, bound);
        String kind = dev.allay.actor.ChatInbox.kindOf(bound.chatType().getRegisteredName());
        if (kind == null) return;
        String from = bound.name().getString();
        if (message instanceof net.minecraft.network.chat.OutgoingChatMessage.Player pm) {
            var sender = server.getPlayerList().getPlayer(pm.message().sender());
            if (sender != null) from = sender.getGameProfile().getName();
        }
        record(from, kind, message.content().getString());
    }

    @Override
    public void sendSystemMessage(net.minecraft.network.chat.Component component, boolean overlay) {
        super.sendSystemMessage(component, overlay);
        if (overlay) return;
        String line = component.getString();
        String[] parsed = dev.allay.actor.ChatInbox.parseSystemChat(line);
        if (parsed != null) record(parsed[0], "chat", parsed[1]);
        else record(null, "system", line);
    }

    private void record(@org.jetbrains.annotations.Nullable String from, String kind, String text) {
        String self = getGameProfile().getName();
        var m = inbox(getUUID()).add(from, kind, text, self);
        // Public chat already reaches agents through ServerEvents; tell them about what is meant for this bot.
        if (m == null || !m.addressed()) return;
        var bridge = dev.allay.server.ServerBridge.get();
        if (bridge == null) return;
        com.google.gson.JsonObject o = m.toJson(System.currentTimeMillis());
        o.remove("age_s");
        o.addProperty("bot", self);
        o.addProperty("untrusted", true);
        bridge.broadcast("chat_to_bot", o);
    }

    @Override
    public boolean isFakePlayer() {
        // Not a FakePlayer: mods should treat bots as regular players (protections, ownership, quests ...).
        return false;
    }
}

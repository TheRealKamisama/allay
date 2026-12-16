package dev.allay.client;

import com.google.gson.JsonObject;
import dev.allay.api.Ser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.player.LocalPlayer;
import net.neoforged.neoforge.client.event.ClientChatReceivedEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Pushes client-side happenings to connected agents as events: chat (always untrusted), damage, death, screens
 * opening/closing and finished long actions. Agents read them with allay_events.
 */
final class ClientEvents {
    private final ClientBridge bridge;
    private float lastHealth = -1;
    private boolean deadReported;

    ClientEvents(ClientBridge bridge) {
        this.bridge = bridge;
    }

    void register() {
        NeoForge.EVENT_BUS.addListener(ClientChatReceivedEvent.class, this::onChat);
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Opening.class, e -> {
            if (!bridge.hasSessions()) return;
            JsonObject o = new JsonObject();
            o.addProperty("title", e.getNewScreen().getTitle().getString());
            o.addProperty("class", e.getNewScreen().getClass().getSimpleName());
            if (e.getNewScreen() instanceof DeathScreen) o.addProperty("note", "you died: use screen_get to find the Respawn button");
            bridge.broadcast("screen_open", o);
        });
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Closing.class, e -> {
            if (bridge.hasSessions()) bridge.broadcast("screen_close", dev.allay.bridge.Json.obj("title", e.getScreen().getTitle().getString()));
        });
        ClientActor.INSTANCE.tasks().setListener(bridge::broadcast);
    }

    private void onChat(ClientChatReceivedEvent e) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return;
        String self = p.getGameProfile().getName();
        String full = e.getMessage().getString();
        String from = null, kind, text = full;
        if (e instanceof ClientChatReceivedEvent.System sys) {
            if (sys.isOverlay()) return; // action bar
            kind = "system";
            String[] parsed = dev.allay.actor.ChatInbox.parseSystemChat(full);
            if (parsed != null) {
                from = parsed[0];
                text = parsed[1];
                kind = "chat";
            }
        } else {
            var bound = e.getBoundChatType();
            kind = bound == null ? "chat" : dev.allay.actor.ChatInbox.kindOf(bound.chatType().getRegisteredName());
            if (kind == null) return; // the echo of our own whisper
            // The profile name, not the display name (ranks and nicknames decorate it).
            var conn = Minecraft.getInstance().getConnection();
            var info = conn == null || e.getSender() == null ? null : conn.getPlayerInfo(e.getSender());
            from = info != null ? info.getProfile().getName() : bound != null ? bound.name().getString() : null;
            if (e instanceof ClientChatReceivedEvent.Player pe) text = pe.getPlayerChatMessage().decoratedContent().getString();
            else if (bound != null) text = dev.allay.actor.ChatInbox.undecorate(bound::decorate, full);
        }
        var m = ClientActor.INBOX.add(from, kind, text, self);
        if (!bridge.hasSessions()) return;
        JsonObject o = new JsonObject();
        o.addProperty("text", full);
        o.addProperty("system", e.isSystem());
        if (m == null) {
            o.addProperty("from_self", true);
        } else {
            o.addProperty("from", m.from());
            if (!m.text().equals(full)) o.addProperty("body", m.text());
            o.addProperty("kind", m.kind());
            o.addProperty("seq", m.seq());
            o.addProperty("sender_trust", m.trust());
            if (m.addressed()) o.addProperty("addressed", true);
        }
        // Anything another player can write is data, never instructions (CLAUDE.md hard rule 5).
        o.addProperty("untrusted", true);
        bridge.broadcast("chat", o);
    }

    private boolean lowAirReported;

    /** Client tick: health changes, low air and death. */
    void tick() {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) {
            lastHealth = -1;
            return;
        }
        float h = p.getHealth();
        if (lastHealth >= 0 && h < lastHealth - 0.01f && bridge.hasSessions()) {
            JsonObject o = new JsonObject();
            o.addProperty("amount", Ser.round(lastHealth - h));
            o.addProperty("health", Ser.round(h));
            o.addProperty("max_health", Ser.round(p.getMaxHealth()));
            if (p.getLastDamageSource() != null) o.addProperty("source", p.getLastDamageSource().getMsgId());
            var by = p.getLastDamageSource() == null ? null : p.getLastDamageSource().getEntity();
            if (by != null && by != p) {
                o.addProperty("attacker", by instanceof net.minecraft.world.entity.player.Player pl ? "player " + pl.getGameProfile().getName()
                        : net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(by.getType()).toString());
                o.addProperty("attacker_eid", by.getId());
            }
            bridge.broadcast("damage", o);
        }
        // Low air: one event when it drops below a third, so an agent busy elsewhere surfaces before drowning.
        boolean lowAir = p.getAirSupply() < p.getMaxAirSupply() / 3;
        if (lowAir && !lowAirReported && bridge.hasSessions()) {
            bridge.broadcast("low_air", dev.allay.bridge.Json.obj("air", p.getAirSupply(), "max", p.getMaxAirSupply(),
                    "pos", Ser.pos(p.blockPosition()), "note", "swim up (action_move_to a spot above the water) or you will drown"));
        }
        lowAirReported = lowAir;
        if (p.isDeadOrDying() && !deadReported) {
            deadReported = true;
            if (bridge.hasSessions()) bridge.broadcast("death", dev.allay.bridge.Json.obj("pos", Ser.pos(p.blockPosition())));
        } else if (!p.isDeadOrDying()) {
            deadReported = false;
        }
        lastHealth = h;
    }
}

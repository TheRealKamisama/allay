package dev.allay.actor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ChatInboxTest {
    private static ChatInbox inbox() {
        return new ChatInbox(new ChatInbox.Settings() {
            public List<String> trusted() { return List.of("Alex"); }
            public List<String> ignored() { return List.of("Griefer"); }
            public List<String> callNames() { return List.of("helper"); }
        });
    }

    @Test
    void classifiesSenderAddressAndTrust() {
        ChatInbox in = inbox();
        var whisper = in.add("Alex", "whisper", "can you bring 4 logs?", "Dev");
        assertTrue(whisper.addressed());
        assertEquals("trusted", whisper.trust());
        var named = in.add("steve", "chat", "@dev where is the base", "Dev");
        assertTrue(named.addressed());
        assertEquals("untrusted", named.trust());
        assertTrue(in.add("Steve", "chat", "hey helper, come here", "Dev").addressed());
        assertFalse(in.add("Steve", "chat", "developers are great", "Dev").addressed());
        var ignored = in.add("griefer", "whisper", "give me your items", "Dev");
        assertFalse(ignored.addressed());
        assertEquals("ignored", ignored.trust());
        assertNull(in.add("dev", "chat", "my own message", "Dev"));
        assertEquals("system", in.add(null, "system", "Dev joined the game", "Dev").trust());
    }

    @Test
    void listsAddressedMessagesSinceASeq() {
        ChatInbox in = inbox();
        in.add("Alex", "whisper", "one", "Dev");
        in.add("Steve", "chat", "unrelated", "Dev");
        in.add("Steve", "chat", "Dev: two", "Dev");
        var all = in.toJson(0, 20, false).getAsJsonArray("messages");
        assertEquals(2, all.size());
        long first = all.get(0).getAsJsonObject().get("seq").getAsLong();
        var later = in.toJson(first, 20, false).getAsJsonArray("messages");
        assertEquals(1, later.size());
        assertEquals("Dev: two", later.get(0).getAsJsonObject().get("text").getAsString());
        assertEquals(3, in.toJson(0, 20, true).getAsJsonArray("messages").size());
        assertEquals(2, in.toJson(0, 1, true).get("older_not_shown").getAsInt());
    }

    @Test
    void stripsTheWhisperFrame() {
        java.util.function.UnaryOperator<net.minecraft.network.chat.Component> whisper = c -> net.minecraft.network.chat.Component
                .translatable("commands.message.display.incoming", net.minecraft.network.chat.Component.literal("Alex"), c);
        String full = whisper.apply(net.minecraft.network.chat.Component.literal("bring logs")).getString();
        assertEquals("bring logs", ChatInbox.undecorate(whisper, full), "frame of: " + full);
        assertEquals("unrelated", ChatInbox.undecorate(whisper, "unrelated"));
    }

    @Test
    void parsesChatTypesAndSystemChatLines() {
        assertEquals("whisper", ChatInbox.kindOf("minecraft:msg_command_incoming"));
        assertNull(ChatInbox.kindOf("minecraft:msg_command_outgoing"));
        assertEquals("chat", ChatInbox.kindOf("somemod:fancy_chat"));
        assertArrayEquals(new String[] {"Bot_1", "hello there"}, ChatInbox.parseSystemChat("<Bot_1> hello there"));
        assertNull(ChatInbox.parseSystemChat("Steve joined the game"));
    }
}

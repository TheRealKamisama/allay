package dev.allay.combat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.allay.bridge.RpcException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TacticTest {
    private static JsonObject json(String s) {
        return JsonParser.parseString(s.replace('\'', '"')).getAsJsonObject();
    }

    private static When.Situation at(double health, double targetHealth, Map<String, String> data) {
        return new When.Situation(health, targetHealth, 6, 2, false, false, true, 10, "standing", data, Set.of("minecraft:speed"), Set.of());
    }

    @Test
    void conditionsNeedEveryKeyToHold() {
        When w = When.parse(json("{'health_below': 0.5, 'target_data': {'17': 3}, 'missing_effect': 'minecraft:strength'}"));
        assertTrue(w.holds(at(0.4, 1, Map.of("17", "3"))));
        assertFalse(w.holds(at(0.6, 1, Map.of("17", "3"))));
        assertFalse(w.holds(at(0.4, 1, Map.of("17", "2"))));
        assertFalse(w.holds(at(0.4, 1, Map.of())));
        assertFalse(When.parse(json("{'missing_effect': 'minecraft:speed'}")).holds(at(1, 1, Map.of())));
        assertTrue(When.parse(null).holds(at(1, 1, Map.of())));
    }

    @Test
    void mistakesAreReportedInsteadOfIgnored() {
        for (String bad : new String[] {"{'stile': 'melee'}", "{'style': 'berserk'}", "{'distance': [9, 3]}", "{'heal_below': 10}",
                "{'shield': 'yes'}", "{'abilities': [{'when': {}}]}", "{'abilities': [{'item': 'x', 'when': {'hp': 1}}]}",
                "{'phases': [{'when': {'health_below': 0.5}, 'set': {'styl': 'melee'}}]}", "{'phases': [{'when': {'health_below': 'low'}, 'set': {}}]}"}) {
            assertThrows(RpcException.class, () -> Tactic.parse(json(bad)), bad);
        }
    }

    @Test
    void laterLayersReplaceSingleKeys() {
        Tactic t = Tactic.parse(Tactic.merge(json("{'style': 'ranged', 'distance': [9, 18]}"), json("{'style': 'melee', 'crits': false}")));
        assertEquals(Tactic.Style.MELEE, t.style());
        assertEquals(9, t.minDistance());
        assertFalse(t.crits());
        assertTrue(t.shield());
    }

    @Test
    void builtinsLoadAndUserFilesWin(@TempDir Path config) throws Exception {
        Path dir = Files.createDirectories(config.resolve("allaymcp/combat"));
        Files.writeString(dir.resolve("mine.json"), json("""
                {'tactics': [{'id': 'golem', 'match': ['mymod:*'], 'tactic': {'style': 'ranged'}},
                             {'id': 'mycreeper', 'match': ['minecraft:creeper'], 'tactic': {'style': 'ranged'}},
                             {'id': 'bad', 'match': ['a:b'], 'tactic': {'style': 'nope'}}],
                 'weapons': [{'items': ['mymod:staff'], 'use': 'click', 'cooldown_ticks': 15}]}""").toString());
        CombatData.reload(config);
        assertEquals(1, CombatData.errors().size(), CombatData.errors().toString());
        assertEquals("golem", CombatData.presetFor("mymod:ice_golem").id());
        assertEquals("mycreeper", CombatData.presetFor("minecraft:creeper").id());
        assertEquals("wither", CombatData.presetFor("minecraft:wither").id());
        assertEquals(15, CombatData.profileFor("mymod:staff").cooldownTicks());
        assertNull(CombatData.profileFor("mymod:sword"));
        Files.delete(dir.resolve("mine.json"));
        CombatData.reload(config);
        assertTrue(CombatData.errors().isEmpty(), CombatData.errors().toString());
    }
}

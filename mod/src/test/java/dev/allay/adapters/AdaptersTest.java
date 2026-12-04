package dev.allay.adapters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AdaptersTest {
    @Test
    void loadsBuiltinsAndUserFilesAndReadsNbtPaths(@TempDir Path config) throws Exception {
        Path dir = Files.createDirectories(config.resolve("allaymcp/adapters"));
        Files.writeString(dir.resolve("techmod.json"), """
                [{"id": "techmod:crusher", "blocks": ["techmod:*"], "menus": ["techmod:crusher"],
                  "slots": {"0": "input", "1": "output"}, "data": {"0": "progress", "1": "energy"},
                  "nbt": {"energy": "Energy.stored", "first": "Items[0].id"}, "notes": "Crushes ores."}]""");
        Files.writeString(dir.resolve("broken.json"), "{ not json");
        Adapters.reload(config);

        assertNotNull(Adapters.forBlock("minecraft:blast_furnace"), "built-in furnace adapter");
        Adapters.Adapter a = Adapters.forBlock("techmod:crusher_mk2");
        assertNotNull(a, "namespace wildcard");
        assertNull(Adapters.forMenu("othermod:crusher"));
        assertTrue(Adapters.errors().stream().anyMatch(e -> e.startsWith("broken.json")));

        assertEquals("output", Adapters.slotRole(a, 1));
        assertEquals(42, Adapters.labelData(a, new int[] {42, 900}).get("progress").getAsInt());

        CompoundTag root = new CompoundTag();
        CompoundTag energy = new CompoundTag();
        energy.putInt("stored", 1234);
        root.put("Energy", energy);
        ListTag items = new ListTag();
        CompoundTag item = new CompoundTag();
        item.putString("id", "minecraft:iron_ore");
        items.add(item);
        root.put("Items", items);
        var fields = Adapters.nbtFields(a, root);
        assertEquals(1234, fields.get("energy").getAsInt());
        assertEquals("minecraft:iron_ore", fields.get("first").getAsString());
    }
}

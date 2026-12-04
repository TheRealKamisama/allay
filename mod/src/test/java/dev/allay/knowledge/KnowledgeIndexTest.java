package dev.allay.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnowledgeIndexTest {
    /** In-memory resources: path -> content. */
    static final class FakeResources implements ResourceManager {
        final Map<ResourceLocation, String> files = new HashMap<>();

        FakeResources put(String id, String content) {
            files.put(ResourceLocation.parse(id), content);
            return this;
        }

        private static Resource res(String content) {
            return new Resource(null, () -> new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        }

        @Override
        public Set<String> getNamespaces() {
            return files.keySet().stream().map(ResourceLocation::getNamespace).collect(Collectors.toSet());
        }

        @Override
        public List<Resource> getResourceStack(ResourceLocation location) {
            String c = files.get(location);
            return c == null ? List.of() : List.of(res(c));
        }

        @Override
        public Map<ResourceLocation, Resource> listResources(String path, Predicate<ResourceLocation> filter) {
            Map<ResourceLocation, Resource> out = new HashMap<>();
            files.forEach((k, v) -> {
                if (k.getPath().startsWith(path + "/") && filter.test(k)) out.put(k, res(v));
            });
            return out;
        }

        @Override
        public Map<ResourceLocation, List<Resource>> listResourceStacks(String path, Predicate<ResourceLocation> filter) {
            Map<ResourceLocation, List<Resource>> out = new HashMap<>();
            listResources(path, filter).forEach((k, v) -> out.put(k, List.of(v)));
            return out;
        }

        @Override
        public Stream<PackResources> listPacks() {
            return Stream.empty();
        }

        @Override
        public Optional<Resource> getResource(ResourceLocation location) {
            String c = files.get(location);
            return c == null ? Optional.empty() : Optional.of(res(c));
        }
    }

    @Test
    void indexesBooksGuidesLangAndQuests(@TempDir Path config) throws Exception {
        FakeResources rm = new FakeResources()
                .put("techmod:patchouli_books/manual/en_us/entries/power/generator.json", """
                        {"name": "Coal Generator", "category": "techmod:power", "pages": [
                          {"type": "patchouli:text", "text": "Burns $(item)coal$() to make $(thing)energy$().$(br2)Connect a cable."},
                          {"type": "patchouli:crafting", "recipe": "techmod:coal_generator", "title": "Recipe"}]}""")
                .put("techmod:patchouli_books/manual/de_de/entries/power/generator.json", "{\"name\": \"Kohlegenerator\"}")
                .put("ae2:ae2guide/items-blocks-machines/inscriber.md", """
                        ---
                        navigation:
                          title: Inscriber
                        ---
                        The <ItemLink id="inscriber" /> presses circuits from silicon.""")
                .put("techmod:lang/en_us.json", """
                        {"block.techmod.crusher": "Crusher",
                         "block.techmod.crusher.tooltip": "Doubles ore output.",
                         "techmod.ponder.crusher.text_1": "Put ore in the top",
                         "item.techmod.gear": "Gear"}""");
        Path chapters = Files.createDirectories(config.resolve("ftbquests/quests/chapters"));
        Files.writeString(chapters.resolve("getting_started.snbt"), """
                {
                	id: "0A1B2C3D4E5F6071"
                	title: "Getting Started"
                	quests: [
                		{
                			title: "Your first machine"
                			description: ["Build a crusher to double your ores.", ""]
                			tasks: [{ id: "1111", item: "techmod:crusher", type: "item" }]
                		}
                	]
                }
                """);

        KnowledgeIndex idx = KnowledgeIndex.build(List.of(rm), config);

        var hits = idx.search("coal generator", null, 5);
        assertFalse(hits.isEmpty());
        KnowledgeIndex.Doc gen = hits.get(0).doc();
        assertEquals("Coal Generator", gen.title());
        assertTrue(gen.text().contains("Burns coal to make energy."), gen.text());
        assertTrue(gen.text().contains("[recipe: techmod:coal_generator]"), gen.text());
        assertEquals(1, idx.sourceCounts().get("patchouli:techmod:manual"), "non-English copies are skipped");

        KnowledgeIndex.Doc inscriber = idx.search("inscriber", "guide", 5).get(0).doc();
        assertEquals("Inscriber", inscriber.title());
        assertTrue(inscriber.text().contains("presses circuits"), inscriber.text());
        assertFalse(inscriber.text().contains("<ItemLink"), "component tags stripped");

        assertTrue(idx.search("doubles ore", "techmod", 5).stream().anyMatch(h -> h.doc().text().contains("Doubles ore output.")));
        assertTrue(idx.search("put ore", null, 5).stream().anyMatch(h -> h.doc().source().equals("lang:techmod")));
        assertTrue(idx.docs().stream().noneMatch(d -> d.text().equals("Gear")), "plain names are not documentation");

        var quest = idx.search("first machine", "ftbquests", 5);
        assertFalse(quest.isEmpty());
        assertTrue(quest.get(0).doc().text().contains("Build a crusher"), quest.get(0).doc().text());
        assertTrue(quest.get(0).doc().text().contains("[needs item techmod:crusher]"));
        assertNotNull(idx.get(quest.get(0).doc().id()));

        var page = idx.toJson(gen, 0, 10);
        assertEquals(10, page.get("next_offset").getAsInt());
    }

    @Test
    void readsQuestTextFromLangFiles(@TempDir Path config) throws Exception {
        Path quests = Files.createDirectories(config.resolve("ftbquests/quests/chapters"));
        Files.writeString(quests.resolve("welcome.snbt"), """
                {
                	id: "061E43DCC3E0E302"
                	quests: [
                		{
                			id: "0017F48E23512C75"
                			tasks: [{
                				id: "22"
                				item: { count: 1, id: "minecraft:oak_log" }
                				type: "item"
                			}]
                		}
                	]
                }
                """);
        Path lang = Files.createDirectories(config.resolve("ftbquests/quests/lang"));
        Files.writeString(lang.resolve("en_us.snbt"), """
                {
                	chapter.061E43DCC3E0E302.title: "Welcome"
                	quest.0017F48E23512C75.title: "[{\\"text\\": \\"\\", \\"color\\": \\"#FFFFFF\\"}, {\\"text\\": \\"Punch a Tree\\"}]"
                	quest.0017F48E23512C75.quest_desc: [
                		"Every journey starts with wood."
                		"[\\"Craft a \\", {\\"text\\": \\"Crafting Table\\", \\"color\\": \\"#55FFFF\\"}, \\".\\"]"
                	]
                }
                """);
        KnowledgeIndex idx = KnowledgeIndex.build(List.of(new FakeResources()), config);
        var doc = idx.search("punch a tree", "ftbquests", 5).get(0).doc();
        assertEquals("Quests: Welcome", doc.title());
        assertTrue(doc.text().contains("# Punch a Tree"), doc.text());
        assertTrue(doc.text().contains("Every journey starts with wood.\nCraft a Crafting Table."), doc.text());
        assertTrue(doc.text().contains("[needs item minecraft:oak_log]"), doc.text());
    }
}

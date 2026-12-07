package dev.allay.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

class RecipeIndexTest {
    @Test
    void findsTheOutputCountInModdedRecipeJson() {
        var hammer = JsonParser.parseString("""
                {"input": {"item": "ftbstuff:compressed_cobblestone", "count": 2},
                 "results": [{"id": "minecraft:gravel", "count": 9}], "type": "ftbstuff:hammer"}""");
        assertEquals(9, RecipeIndex.outputCount(hammer, "minecraft:gravel", false));
        // Counts under input keys never count as output.
        assertEquals(1, RecipeIndex.outputCount(hammer, "ftbstuff:compressed_cobblestone", false));
        var jar = JsonParser.parseString("""
                {"output_items": [{"id": "minecraft:iron_ingot", "count": 1}]}""");
        assertEquals(1, RecipeIndex.outputCount(jar, "minecraft:iron_ingot", false));
    }
}

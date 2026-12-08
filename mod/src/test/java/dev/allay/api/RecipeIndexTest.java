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

    @Test
    void readsMachineRecipeInputsWithCounts() {
        java.util.function.Predicate<String> isItem = id -> id.startsWith("minecraft:") || id.startsWith("mekanism:");
        java.util.function.Function<String, java.util.List<String>> tags = t -> t.equals("c:ingots/osmium")
                ? java.util.List.of("mekanism:ingot_osmium") : java.util.List.of();
        var infusing = JsonParser.parseString("""
                {"type": "mekanism:metallurgic_infusing", "item_input": {"tag": "c:ingots/osmium", "count": 1},
                 "chemical_input": {"chemical": "mekanism:redstone", "amount": 20},
                 "output": {"id": "mekanism:basic_control_circuit", "count": 1}, "per_tick_usage": false}""");
        var other = new com.google.gson.JsonArray();
        var ings = RecipeIndex.machineIngredients(infusing, other, isItem, tags);
        assertEquals(1, ings.size());
        assertEquals("c:ingots/osmium", ings.get(0).getAsJsonObject().get("tag").getAsString());
        assertEquals("mekanism:ingot_osmium", ings.get(0).getAsJsonObject().getAsJsonArray("items").get(0).getAsString());
        assertEquals(false, ings.get(0).getAsJsonObject().has("count"));
        assertEquals("mekanism:redstone", other.get(0).getAsJsonObject().get("chemical").getAsString());
        assertEquals(20, other.get(0).getAsJsonObject().get("amount").getAsInt());

        // Separate inputs in an array, a wrapped one with an amount, and alternatives under "ingredient".
        var press = JsonParser.parseString("""
                {"inputs": [{"item": "minecraft:iron_ingot", "count": 2}, {"ingredient": {"item": "minecraft:coal"}, "amount": 3}],
                 "catalyst": {"ingredient": [{"item": "minecraft:sand"}, {"item": "minecraft:red_sand"}]},
                 "result": {"id": "minecraft:iron_block"}, "energy": 2000}""");
        other = new com.google.gson.JsonArray();
        ings = RecipeIndex.machineIngredients(press, other, isItem, tags);
        assertEquals(3, ings.size());
        assertEquals(2, ings.get(0).getAsJsonObject().get("count").getAsInt());
        assertEquals(3, ings.get(1).getAsJsonObject().get("count").getAsInt());
        assertEquals(2, ings.get(2).getAsJsonObject().getAsJsonArray("items").size());
        assertEquals(0, other.size());

        // Immersive Engineering's sized ingredients.
        var mold = JsonParser.parseString("""
                {"type": "immersiveengineering:blueprint", "category": "molds", "result": {"id": "minecraft:stone"},
                 "inputs": [{"basePredicate": {"tag": "c:ingots/osmium"}, "count": 3}, {"item": "minecraft:shears"}]}""");
        other = new com.google.gson.JsonArray();
        ings = RecipeIndex.machineIngredients(mold, other, isItem, tags);
        assertEquals(2, ings.size());
        assertEquals("c:ingots/osmium", ings.get(0).getAsJsonObject().get("tag").getAsString());
        assertEquals(3, ings.get(0).getAsJsonObject().get("count").getAsInt());
        assertEquals("minecraft:shears", ings.get(1).getAsJsonObject().getAsJsonArray("items").get(0).getAsString());
    }
}

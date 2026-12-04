package dev.allay.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** Small builder for the JSON Schemas that describe method parameters (published through rpc.describe). */
public final class Schema {
    private final JsonObject properties = new JsonObject();
    private final JsonArray required = new JsonArray();

    private Schema() {}

    public static Schema object() {
        return new Schema();
    }

    /** Optional property. */
    public Schema opt(String name, JsonObject type, String description) {
        JsonObject t = type.deepCopy();
        t.addProperty("description", description);
        properties.add(name, t);
        return this;
    }

    /** Required property. */
    public Schema req(String name, JsonObject type, String description) {
        opt(name, type, description);
        required.add(name);
        return this;
    }

    public JsonObject build() {
        JsonObject o = new JsonObject();
        o.addProperty("type", "object");
        o.add("properties", properties.deepCopy());
        if (!required.isEmpty()) o.add("required", required.deepCopy());
        return o;
    }

    public static JsonObject empty() {
        return object().build();
    }

    // ---- type helpers -------------------------------------------------------------------------------------

    public static JsonObject str() {
        return type("string");
    }

    public static JsonObject bool() {
        return type("boolean");
    }

    public static JsonObject bool(boolean dflt) {
        return withDefault(type("boolean"), new JsonPrimitive(dflt));
    }

    public static JsonObject integer() {
        return type("integer");
    }

    public static JsonObject integer(int min, int max, int dflt) {
        JsonObject t = type("integer");
        t.addProperty("minimum", min);
        t.addProperty("maximum", max);
        t.addProperty("default", dflt);
        return t;
    }

    public static JsonObject number() {
        return type("number");
    }

    public static JsonObject number(double min, double max, double dflt) {
        JsonObject t = type("number");
        t.addProperty("minimum", min);
        t.addProperty("maximum", max);
        t.addProperty("default", dflt);
        return t;
    }

    public static JsonObject array(JsonObject items) {
        JsonObject t = type("array");
        t.add("items", items);
        return t;
    }

    public static JsonObject enumOf(String... values) {
        JsonObject t = type("string");
        JsonArray a = new JsonArray();
        for (String v : values) a.add(v);
        t.add("enum", a);
        return t;
    }

    public static JsonObject enumOf(String dflt, String... values) {
        JsonObject t = enumOf(values);
        t.addProperty("default", dflt);
        return t;
    }

    public static JsonObject anyObject() {
        return type("object");
    }

    /** Integer block position {x,y,z}. */
    public static JsonObject pos() {
        JsonObject t = Schema.object()
                .req("x", integer(), "X")
                .req("y", integer(), "Y")
                .req("z", integer(), "Z")
                .build();
        t.addProperty("additionalProperties", false);
        return t;
    }

    /** Precise position {x,y,z} with doubles. */
    public static JsonObject vec() {
        return Schema.object()
                .req("x", number(), "X")
                .req("y", number(), "Y")
                .req("z", number(), "Z")
                .build();
    }

    private static JsonObject type(String type) {
        JsonObject t = new JsonObject();
        t.addProperty("type", type);
        return t;
    }

    private static JsonObject withDefault(JsonObject t, JsonPrimitive dflt) {
        t.add("default", dflt);
        return t;
    }
}

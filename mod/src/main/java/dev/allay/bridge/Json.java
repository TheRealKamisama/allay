package dev.allay.bridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.Collection;

/** Gson helpers shared by the bridge. */
public final class Json {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    private Json() {}

    public static JsonElement toTree(Object value) {
        if (value == null) return JsonNull.INSTANCE;
        if (value instanceof JsonElement e) return e;
        if (value instanceof String s) return new JsonPrimitive(s);
        if (value instanceof Number n) return new JsonPrimitive(n);
        if (value instanceof Boolean b) return new JsonPrimitive(b);
        return GSON.toJsonTree(value);
    }

    /** {@code obj("a", 1, "b", "x")} → {"a":1,"b":"x"}; null values are skipped. */
    public static JsonObject obj(Object... kv) {
        if (kv.length % 2 != 0) throw new IllegalArgumentException("odd key/value count");
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            Object v = kv[i + 1];
            if (v != null) o.add((String) kv[i], toTree(v));
        }
        return o;
    }

    public static JsonArray arr(Collection<?> items) {
        JsonArray a = new JsonArray();
        for (Object o : items) a.add(toTree(o));
        return a;
    }

    public static JsonArray strings(Collection<String> items) {
        JsonArray a = new JsonArray();
        for (String s : items) a.add(s);
        return a;
    }
}

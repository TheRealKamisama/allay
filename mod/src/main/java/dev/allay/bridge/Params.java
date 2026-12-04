package dev.allay.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import org.jetbrains.annotations.Nullable;

/** Typed, validating access to a request's params object. Errors become INVALID_PARAMS responses. */
public final class Params {
    private final JsonObject raw;

    public Params(@Nullable JsonObject raw) {
        this.raw = raw == null ? new JsonObject() : raw;
    }

    public JsonObject raw() {
        return raw;
    }

    public boolean has(String name) {
        return raw.has(name) && !raw.get(name).isJsonNull();
    }

    public String str(String name) {
        return prim(name, true).getAsString();
    }

    public @Nullable String optStr(String name) {
        return has(name) ? str(name) : null;
    }

    public String str(String name, String dflt) {
        return has(name) ? str(name) : dflt;
    }

    public int integer(String name) {
        JsonElement e = prim(name, true);
        try {
            double d = e.getAsDouble();
            if (d != Math.rint(d)) throw RpcException.invalidParams("'" + name + "' must be an integer");
            return (int) d;
        } catch (NumberFormatException | UnsupportedOperationException ex) {
            throw RpcException.invalidParams("'" + name + "' must be an integer");
        }
    }

    public int integer(String name, int dflt) {
        return has(name) ? integer(name) : dflt;
    }

    /** Integer clamped into [min, max]; out-of-range values are clamped rather than rejected. */
    public int integer(String name, int dflt, int min, int max) {
        return Math.max(min, Math.min(max, integer(name, dflt)));
    }

    public double number(String name) {
        try {
            return prim(name, true).getAsDouble();
        } catch (NumberFormatException | UnsupportedOperationException ex) {
            throw RpcException.invalidParams("'" + name + "' must be a number");
        }
    }

    public double number(String name, double dflt) {
        return has(name) ? number(name) : dflt;
    }

    public boolean bool(String name, boolean dflt) {
        if (!has(name)) return dflt;
        JsonElement e = raw.get(name);
        if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean();
        throw RpcException.invalidParams("'" + name + "' must be a boolean");
    }

    public JsonObject obj(String name) {
        if (!has(name)) throw RpcException.invalidParams("missing '" + name + "'");
        JsonElement e = raw.get(name);
        if (!e.isJsonObject()) throw RpcException.invalidParams("'" + name + "' must be an object");
        return e.getAsJsonObject();
    }

    public @Nullable JsonObject optObj(String name) {
        return has(name) ? obj(name) : null;
    }

    public JsonArray arr(String name) {
        if (!has(name)) throw RpcException.invalidParams("missing '" + name + "'");
        JsonElement e = raw.get(name);
        if (!e.isJsonArray()) throw RpcException.invalidParams("'" + name + "' must be an array");
        return e.getAsJsonArray();
    }

    /** A list of strings; a single string is accepted as a one-element list. Missing → empty list. */
    public List<String> strings(String name) {
        List<String> out = new ArrayList<>();
        if (!has(name)) return out;
        JsonElement e = raw.get(name);
        if (e.isJsonPrimitive()) {
            out.add(e.getAsString());
            return out;
        }
        if (!e.isJsonArray()) throw RpcException.invalidParams("'" + name + "' must be a string array");
        for (JsonElement x : e.getAsJsonArray()) out.add(x.getAsString());
        return out;
    }

    /** Integer {x,y,z} object as int[3]. */
    public int[] ipos(String name) {
        JsonObject o = obj(name);
        Params p = new Params(o);
        try {
            return new int[] {p.integer("x"), p.integer("y"), p.integer("z")};
        } catch (RpcException ex) {
            throw RpcException.invalidParams("'" + name + "' must be {x,y,z} integers");
        }
    }

    /** Double {x,y,z} object as double[3]. */
    public double[] vec(String name) {
        JsonObject o = obj(name);
        Params p = new Params(o);
        return new double[] {p.number("x"), p.number("y"), p.number("z")};
    }

    private JsonElement prim(String name, boolean required) {
        if (!has(name)) {
            if (required) throw RpcException.invalidParams("missing '" + name + "'");
            return null;
        }
        JsonElement e = raw.get(name);
        if (!e.isJsonPrimitive()) throw RpcException.invalidParams("'" + name + "' must be a primitive value");
        return e;
    }
}

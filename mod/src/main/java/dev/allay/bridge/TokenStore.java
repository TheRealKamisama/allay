package dev.allay.bridge;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.jetbrains.annotations.Nullable;

/**
 * Bearer tokens and the principals they map to. Tokens are kept only as SHA-256 hashes in memory and compared
 * in constant time across all entries.
 */
public final class TokenStore {
    private record Entry(String name, byte[] hash, Set<Scope> scopes) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private final List<Entry> entries = new ArrayList<>();

    public synchronized void add(String name, String token, Set<Scope> scopes) {
        entries.add(new Entry(name, sha256(token), Set.copyOf(scopes)));
    }

    public synchronized int size() {
        return entries.size();
    }

    /** Returns the principal for a token, or null. Always scans every entry to keep timing uniform. */
    public synchronized @Nullable Principal authenticate(@Nullable String token) {
        if (token == null || token.isEmpty()) return null;
        byte[] h = sha256(token);
        Entry match = null;
        for (Entry e : entries) {
            if (MessageDigest.isEqual(e.hash, h) && match == null) match = e;
        }
        return match == null ? null : new Principal(match.name, match.scopes);
    }

    public static String generateToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Extracts the token from an "Authorization: Bearer x" header value. */
    public static @Nullable String bearer(@Nullable String header) {
        if (header == null) return null;
        String h = header.trim();
        if (h.regionMatches(true, 0, "Bearer ", 0, 7)) return h.substring(7).trim();
        return null;
    }

    // ---- file formats ---------------------------------------------------------------------------------------

    /**
     * Client: a single token in a text file, created on first use. Returns the token so it can be shown to
     * the user in-game.
     */
    public static String loadOrCreateTokenFile(Path file) throws IOException {
        if (Files.exists(file)) {
            String t = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (!t.isEmpty()) return t;
        }
        String token = generateToken();
        writePrivate(file, token + "\n");
        return token;
    }

    /**
     * Server: {@code {"tokens":[{"name":..,"token":..,"scopes":[..]}]}}. Created with one admin token on first
     * start. Returns the parsed store.
     */
    public static TokenStore loadOrCreateJson(Path file) throws IOException {
        if (!Files.exists(file)) {
            JsonObject root = new JsonObject();
            JsonArray arr = new JsonArray();
            JsonObject admin = new JsonObject();
            admin.addProperty("name", "admin");
            admin.addProperty("token", generateToken());
            JsonArray scopes = new JsonArray();
            scopes.add("admin");
            admin.add("scopes", scopes);
            arr.add(admin);
            JsonObject reader = new JsonObject();
            reader.addProperty("name", "observer");
            reader.addProperty("token", generateToken());
            JsonArray rs = new JsonArray();
            rs.add("read");
            reader.add("scopes", rs);
            arr.add(reader);
            root.add("tokens", arr);
            root.addProperty(
                    "_comment",
                    "Bearer tokens for the Allay server bridge. Scopes: read, act, build, bot, admin. Keep this file secret.");
            writePrivate(file, new GsonBuilder().setPrettyPrinting().create().toJson(root));
        }
        JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        TokenStore store = new TokenStore();
        for (JsonElement el : root.getAsJsonArray("tokens")) {
            JsonObject o = el.getAsJsonObject();
            String token = o.get("token").getAsString();
            if (token.length() < 16) throw new IOException("token '" + o.get("name") + "' is too short (min 16 chars)");
            List<String> scopes = new ArrayList<>();
            for (JsonElement s : o.getAsJsonArray("scopes")) scopes.add(s.getAsString());
            store.add(o.get("name").getAsString(), token, Scope.parseAll(scopes));
        }
        return store;
    }

    private static void writePrivate(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // Windows: rely on the user profile's ACLs.
        }
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

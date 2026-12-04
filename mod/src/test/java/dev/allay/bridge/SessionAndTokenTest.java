package dev.allay.bridge;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionAndTokenTest {
    @Test
    void tokenStoreAuthenticatesOnlyExactTokens() {
        TokenStore store = new TokenStore();
        store.add("a", "token-aaaaaaaaaaaaaaaa", Set.of(Scope.READ));
        store.add("b", "token-bbbbbbbbbbbbbbbb", Set.of(Scope.ADMIN));
        assertEquals("b", store.authenticate("token-bbbbbbbbbbbbbbbb").name());
        assertNull(store.authenticate("token-bbbbbbbbbbbbbbb"));
        assertNull(store.authenticate(""));
        assertNull(store.authenticate(null));
    }

    @Test
    void bearerParsing() {
        assertEquals("abc", TokenStore.bearer("Bearer abc"));
        assertEquals("abc", TokenStore.bearer("bearer   abc "));
        assertNull(TokenStore.bearer("Basic abc"));
        assertNull(TokenStore.bearer(null));
    }

    @Test
    void generatedTokensAreLongAndUnique() {
        String a = TokenStore.generateToken();
        assertTrue(a.length() >= 40);
        assertNotEquals(a, TokenStore.generateToken());
    }

    @Test
    void serverTokenFileIsCreatedAndReloaded(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("allaymcp/tokens.json");
        TokenStore first = TokenStore.loadOrCreateJson(f);
        assertEquals(2, first.size());
        String json = Files.readString(f);
        assertTrue(json.contains("\"admin\""));
        TokenStore again = TokenStore.loadOrCreateJson(f);
        assertEquals(2, again.size());
    }

    @Test
    void clientTokenFileIsStable(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("client-token.txt");
        String t = TokenStore.loadOrCreateTokenFile(f);
        assertEquals(t, TokenStore.loadOrCreateTokenFile(f));
    }

    @Test
    void scopeRestrictionIntersectsAndExpandsAdmin() {
        Session admin = new Session(new Principal("x", EnumSet.of(Scope.ADMIN)), new CapturingOutbound(), 10, 10);
        assertTrue(admin.allows(Scope.BOT));
        admin.restrictScopes(EnumSet.of(Scope.READ, Scope.ACT));
        assertTrue(admin.allows(Scope.ACT));
        assertFalse(admin.allows(Scope.BOT));
        assertFalse(admin.allows(Scope.ADMIN));

        Session reader = new Session(new Principal("y", EnumSet.of(Scope.READ)), new CapturingOutbound(), 10, 10);
        reader.restrictScopes(EnumSet.of(Scope.ADMIN));
        assertTrue(reader.allows(Scope.READ));
        assertFalse(reader.allows(Scope.ACT), "server grants cannot widen the token's own scopes");
    }

    @Test
    void rateLimiterRefills() {
        RateLimiter rl = new RateLimiter(2, 1);
        long t = System.nanoTime();
        assertTrue(rl.tryAcquire(t));
        assertTrue(rl.tryAcquire(t));
        assertFalse(rl.tryAcquire(t));
        assertTrue(rl.tryAcquire(t + 1_100_000_000L));
    }
}

package dev.allay.bridge;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real socket round trip through Netty's WebSocket codec, using the JDK client. */
class BridgeServerTest {
    private BridgeServer server;
    private int port;
    private final String token = TokenStore.generateToken();

    @BeforeEach
    void start() throws Exception {
        TokenStore tokens = new TokenStore();
        tokens.add("tester", token, EnumSet.of(Scope.READ));
        RpcRegistry<Params> reg = new RpcRegistry<>();
        reg.register(RpcMethod.<Params>builder("echo.say")
                .params(Schema.object().req("text", Schema.str(), "What to echo"))
                .handler(p -> p.str("text")));
        server = new BridgeServer(
                new BridgeServer.Settings("test", "127.0.0.1", 0, "/allay", 64 * 1024, 100, 100, false),
                tokens, new Dispatcher<>(reg, new TestHost(), null), s -> {}, s -> {});
        port = server.start();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private CompletableFuture<WebSocket> connect(String tok, LinkedBlockingQueue<String> inbox, boolean withOrigin) {
        var builder = HttpClient.newHttpClient().newWebSocketBuilder();
        if (tok != null) builder.header("Authorization", "Bearer " + tok);
        // The JDK client never sends Origin on its own; emulate a browser when asked.
        if (withOrigin) builder.header("Origin", "https://evil.example");
        return builder.buildAsync(URI.create("ws://127.0.0.1:" + port + "/allay"), new WebSocket.Listener() {
            final StringBuilder buf = new StringBuilder();

            @Override
            public CompletableFuture<?> onText(WebSocket ws, CharSequence data, boolean last) {
                buf.append(data);
                if (last) {
                    inbox.add(buf.toString());
                    buf.setLength(0);
                }
                ws.request(1);
                return null;
            }
        });
    }

    @Test
    void authenticatedRoundTrip() throws Exception {
        var inbox = new LinkedBlockingQueue<String>();
        WebSocket ws = connect(token, inbox, false).get(5, TimeUnit.SECONDS);
        ws.sendText("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"echo.say\",\"params\":{\"text\":\"hi\"}}", true);
        String reply = inbox.poll(5, TimeUnit.SECONDS);
        assertNotNull(reply);
        assertEquals("hi", JsonParser.parseString(reply).getAsJsonObject().get("result").getAsString());
        // A misspelt parameter is an error that names the valid ones, never silently ignored.
        ws.sendText("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"echo.say\",\"params\":{\"txt\":\"hi\"}}", true);
        String bad = inbox.poll(5, TimeUnit.SECONDS);
        assertTrue(bad.contains("-32602") && bad.contains("unknown parameter txt") && bad.contains("valid parameters: text"), bad);
        ws.sendText("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"rpc.hello\"}", true);
        assertTrue(inbox.poll(5, TimeUnit.SECONDS).contains("\"protocol\":1"));
        assertEquals(1, server.sessions().size());
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(5, TimeUnit.SECONDS);
    }

    @Test
    void rejectsBadTokenAndBrowserOrigin() {
        var inbox = new LinkedBlockingQueue<String>();
        var bad = assertThrows(Exception.class, () -> connect("wrong-token-xxxxxxxxxxxx", inbox, false).get(5, TimeUnit.SECONDS));
        assertTrue(rootMessage(bad).contains("401") || rootMessage(bad).toLowerCase().contains("handshake"), rootMessage(bad));
        assertThrows(Exception.class, () -> connect(null, inbox, false).get(5, TimeUnit.SECONDS));
        assertThrows(Exception.class, () -> connect(token, inbox, true).get(5, TimeUnit.SECONDS));
        assertEquals(0, server.sessions().size());
    }

    private static String rootMessage(Throwable t) {
        while ((t instanceof CompletionException || t instanceof java.util.concurrent.ExecutionException) && t.getCause() != null) t = t.getCause();
        return String.valueOf(t);
    }
}

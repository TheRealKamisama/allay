package dev.allay.gametest;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jetbrains.annotations.Nullable;

/**
 * Non-blocking WebSocket JSON-RPC client for GameTests. GameTests run on the server thread, which also executes
 * bridge requests, so tests must never block: they send, then poll {@link #response} from succeedWhen.
 */
public final class BridgeTestClient {
    private final Map<Integer, JsonObject> responses = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger();
    private final CompletableFuture<WebSocket> ws;
    /** Sends chained one after another: WebSocket allows only one outstanding sendText, and a second one fails silently. */
    private CompletableFuture<WebSocket> sends;
    private volatile @Nullable Throwable error;

    public BridgeTestClient(int port, String token) {
        this.ws = HttpClient.newHttpClient().newWebSocketBuilder()
                .header("Authorization", "Bearer " + token)
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/allay"), new WebSocket.Listener() {
                    final StringBuilder buf = new StringBuilder();

                    @Override
                    public CompletableFuture<?> onText(WebSocket w, CharSequence data, boolean last) {
                        buf.append(data);
                        if (last) {
                            JsonObject o = JsonParser.parseString(buf.toString()).getAsJsonObject();
                            buf.setLength(0);
                            if (o.has("id") && !o.get("id").isJsonNull()) responses.put(o.get("id").getAsInt(), o);
                        }
                        w.request(1);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket w, Throwable t) {
                        error = t;
                    }
                });
        ws.exceptionally(t -> {
            error = t;
            return null;
        });
        sends = ws;
    }

    /** Sends a request; returns its id. Safe to call before the socket is open (queued on the future). */
    public int call(String method, JsonObject params) {
        int id = ids.incrementAndGet();
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", id);
        req.addProperty("method", method);
        req.add("params", params);
        synchronized (this) {
            sends = sends.thenCompose(w -> w.sendText(req.toString(), true)).whenComplete((w, t) -> {
                if (t != null) error = t;
            });
        }
        return id;
    }

    public @Nullable JsonObject response(int id) {
        return responses.get(id);
    }

    public boolean connected() {
        return ws.isDone() && !ws.isCompletedExceptionally();
    }

    public @Nullable Throwable error() {
        return error;
    }

    public void close() {
        synchronized (this) {
            sends = sends.thenCompose(w -> w.sendClose(WebSocket.NORMAL_CLOSURE, "done"));
        }
    }
}

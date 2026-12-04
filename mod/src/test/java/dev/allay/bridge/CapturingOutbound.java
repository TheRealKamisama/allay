package dev.allay.bridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

final class CapturingOutbound implements Session.Outbound {
    final List<String> sent = new CopyOnWriteArrayList<>();
    boolean open = true;

    @Override
    public void send(String text) {
        sent.add(text);
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() {
        open = false;
    }

    JsonObject last() {
        return JsonParser.parseString(sent.get(sent.size() - 1)).getAsJsonObject();
    }
}

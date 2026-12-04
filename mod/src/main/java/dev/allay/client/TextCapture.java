package dev.allay.client;

import com.google.gson.JsonArray;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.util.FormattedCharSequence;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Records the text the game draws (with GUI-space positions) during the last screen and HUD frames. This is the
 * "virtual screen": it reads any mod's GUI or HUD overlay without knowing anything about the mod. Only active while
 * an agent is connected.
 */
public final class TextCapture {
    public enum Channel { SCREEN, HUD }

    public record Text(String text, int x, int y) {}

    private static final int MAX_PER_FRAME = 400;

    public static volatile boolean enabled;

    private static Channel active;
    private static final List<Text> building = new ArrayList<>();
    private static final List<String> tooltipBuilding = new ArrayList<>();
    private static volatile List<Text> lastScreen = List.of();
    private static volatile List<Text> lastHud = List.of();
    private static volatile List<String> lastTooltip = List.of();
    private static volatile long lastScreenFrame;

    private TextCapture() {}

    public static void begin(Channel c) {
        if (!enabled) return;
        active = c;
        building.clear();
        if (c == Channel.SCREEN) tooltipBuilding.clear();
    }

    public static void end(Channel c) {
        if (active != c) return;
        active = null;
        List<Text> copy = List.copyOf(building);
        if (c == Channel.SCREEN) {
            lastScreen = copy;
            lastTooltip = List.copyOf(tooltipBuilding);
            lastScreenFrame = System.nanoTime();
        } else {
            lastHud = copy;
        }
    }

    public static void text(String s, float x, float y, Matrix4f pose) {
        if (active == null || s.isBlank() || building.size() >= MAX_PER_FRAME) return;
        Vector3f v = pose.transformPosition(x, y, 0, new Vector3f());
        building.add(new Text(s, Math.round(v.x), Math.round(v.y)));
    }

    public static void text(FormattedCharSequence seq, float x, float y, Matrix4f pose) {
        if (active == null || building.size() >= MAX_PER_FRAME) return;
        text(plain(seq), x, y, pose);
    }

    public static void tooltipLine(FormattedCharSequence seq) {
        if (active != Channel.SCREEN || tooltipBuilding.size() > 40) return;
        String s = plain(seq);
        if (!s.isBlank()) tooltipBuilding.add(s);
    }

    public static String plain(FormattedCharSequence seq) {
        StringBuilder sb = new StringBuilder();
        seq.accept((i, style, cp) -> {
            sb.appendCodePoint(cp);
            return true;
        });
        return sb.toString();
    }

    public static List<Text> screen() {
        return lastScreen;
    }

    /** Text drawn last frame inside a rectangle (GUI coordinates), joined in reading order. */
    public static String textIn(int x, int y, int w, int h) {
        return lastScreen.stream()
                .filter(t -> t.x() >= x - 2 && t.x() < x + w && t.y() >= y - 2 && t.y() < y + h)
                .sorted(java.util.Comparator.comparingInt(Text::y).thenComparingInt(Text::x))
                .map(Text::text)
                .collect(java.util.stream.Collectors.joining(" "))
                .strip();
    }

    public static List<Text> hud() {
        return lastHud;
    }

    public static List<String> tooltip() {
        return lastTooltip;
    }

    public static long screenAgeMillis() {
        return lastScreenFrame == 0 ? -1 : (System.nanoTime() - lastScreenFrame) / 1_000_000;
    }

    /** Compact rows [x, y, "text"], reading order, duplicates (shadows, re-draws) removed. */
    public static JsonArray toJson(List<Text> texts, int limit) {
        List<Text> sorted = new ArrayList<>(texts);
        sorted.sort((a, b) -> a.y != b.y ? Integer.compare(a.y, b.y) : Integer.compare(a.x, b.x));
        Set<String> seen = new LinkedHashSet<>();
        JsonArray out = new JsonArray();
        for (Text t : sorted) {
            if (!seen.add(t.x + "," + t.y + "," + t.text)) continue;
            if (out.size() >= limit) break;
            JsonArray row = new JsonArray();
            row.add(t.x);
            row.add(t.y);
            row.add(t.text);
            out.add(row);
        }
        return out;
    }
}

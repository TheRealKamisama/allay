package dev.allay.knowledge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.minecraft.locale.Language;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A plain-text index of a modpack's in-game documentation, built from resources and config files without any
 * mod being a compile dependency:
 * <ul>
 *   <li>Patchouli books (entries under {@code patchouli_books}, assets or data)</li>
 *   <li>Modonomicon books ({@code modonomicon/books})</li>
 *   <li>Markdown guides: GuideME / AE2 ({@code guides}, {@code ae2guide}) and any other {@code .md} in those folders</li>
 *   <li>Lang text that explains things: tooltips, descriptions, Ponder scenes, JEI info (grouped by key prefix)</li>
 *   <li>FTB Quests chapters ({@code config/ftbquests})</li>
 * </ul>
 */
public final class KnowledgeIndex {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/knowledge");
    private static final int MAX_DOCS = 30_000;
    private static final int MAX_DOC_CHARS = 30_000;

    public record Doc(String id, String source, String mod, String title, String text) {}

    private final List<Doc> docs = new ArrayList<>();
    private final Map<String, Doc> byId = new HashMap<>();
    private final Map<String, Integer> sourceCounts = new TreeMap<>();

    public List<Doc> docs() {
        return docs;
    }

    public Doc get(String id) {
        return byId.get(id);
    }

    public Map<String, Integer> sourceCounts() {
        return sourceCounts;
    }

    private void add(String id, String source, String mod, String title, String text) {
        if (docs.size() >= MAX_DOCS || byId.containsKey(id)) return;
        String t = text.strip();
        if (t.isEmpty() && title.isBlank()) return;
        if (t.length() > MAX_DOC_CHARS) t = t.substring(0, MAX_DOC_CHARS) + " …";
        Doc d = new Doc(id, source, mod, title.isBlank() ? id : title.strip(), t);
        docs.add(d);
        byId.put(id, d);
        sourceCounts.merge(source, 1, Integer::sum);
    }

    // ---- building ------------------------------------------------------------------------------------------------

    public static KnowledgeIndex build(List<ResourceManager> managers, Path configDir) {
        long t0 = System.nanoTime();
        KnowledgeIndex idx = new KnowledgeIndex();
        for (ResourceManager rm : managers) {
            idx.safely("patchouli", () -> idx.patchouli(rm));
            idx.safely("modonomicon", () -> idx.modonomicon(rm));
            idx.safely("guides", () -> idx.markdown(rm, "guides"));
            idx.safely("ae2guide", () -> idx.markdown(rm, "ae2guide"));
            idx.safely("lang", () -> idx.lang(rm));
        }
        idx.safely("ftbquests", () -> idx.ftbQuests(configDir.resolve("ftbquests")));
        LOG.info("Knowledge index: {} documents {} in {} ms", idx.docs.size(), idx.sourceCounts,
                (System.nanoTime() - t0) / 1_000_000);
        return idx;
    }

    private void safely(String what, ThrowingRunnable r) {
        try {
            r.run();
        } catch (Exception | LinkageError e) {
            LOG.warn("Knowledge source {} failed: {}", what, e.toString());
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String read(Resource r) throws IOException {
        try (Reader in = r.openAsReader()) {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = in.read(buf)) > 0 && sb.length() < 2_000_000) sb.append(buf, 0, n);
            return sb.toString();
        }
    }

    private static final Pattern PATCHOULI_MACRO = Pattern.compile("\\$\\((?:l:[^)]*|[^)]{0,24})\\)");
    private static final Pattern MC_FORMAT = Pattern.compile("§.");

    /** Strips Patchouli/Modonomicon formatting macros and translates keys. */
    static String clean(String s) {
        String t = tr(s);
        t = t.replace("$(br2)", "\n\n").replace("$(br)", "\n").replace("$(li)", "\n- ");
        t = PATCHOULI_MACRO.matcher(t).replaceAll("");
        return MC_FORMAT.matcher(t).replaceAll("");
    }

    /** Translates a string if it is a known translation key. */
    static String tr(String s) {
        if (s.indexOf(' ') < 0 && s.indexOf('.') > 0) {
            Language l = Language.getInstance();
            if (l.has(s)) return l.getOrDefault(s);
        }
        return s;
    }

    private void patchouli(ResourceManager rm) throws IOException {
        Map<ResourceLocation, Resource> res = rm.listResources("patchouli_books",
                rl -> rl.getPath().endsWith(".json") && rl.getPath().contains("/entries/")
                        && (rl.getPath().contains("/en_us/") || !rl.getPath().matches(".*/[a-z]{2}_[a-z]{2}/.*")));
        for (var e : res.entrySet()) {
            JsonObject o = parse(e.getValue());
            if (o == null) continue;
            String book = e.getKey().getPath().split("/")[1];
            StringBuilder sb = new StringBuilder();
            if (o.has("category")) sb.append("Category: ").append(o.get("category").getAsString()).append('\n');
            pages(o.get("pages"), sb);
            add("patchouli:" + e.getKey(), "patchouli:" + e.getKey().getNamespace() + ":" + book, e.getKey().getNamespace(),
                    clean(str(o, "name")), sb.toString());
        }
    }

    private void modonomicon(ResourceManager rm) throws IOException {
        Map<ResourceLocation, Resource> res = rm.listResources("modonomicon/books",
                rl -> rl.getPath().endsWith(".json") && rl.getPath().contains("/entries/"));
        for (var e : res.entrySet()) {
            JsonObject o = parse(e.getValue());
            if (o == null) continue;
            StringBuilder sb = new StringBuilder();
            if (o.has("description")) sb.append(clean(str(o, "description"))).append('\n');
            pages(o.get("pages"), sb);
            add("modonomicon:" + e.getKey(), "modonomicon:" + e.getKey().getNamespace(), e.getKey().getNamespace(),
                    clean(str(o, "name")), sb.toString());
        }
    }

    private static void pages(JsonElement pages, StringBuilder sb) {
        if (pages == null || !pages.isJsonArray()) return;
        for (JsonElement pe : pages.getAsJsonArray()) {
            if (!pe.isJsonObject()) continue;
            JsonObject p = pe.getAsJsonObject();
            String title = str(p, "title");
            if (!title.isEmpty()) sb.append("## ").append(clean(title)).append('\n');
            for (String key : List.of("recipe", "recipe2", "item", "entity", "multiblock_id")) {
                if (p.has(key) && p.get(key).isJsonPrimitive()) sb.append('[').append(key).append(": ").append(p.get(key).getAsString()).append("]\n");
            }
            String text = str(p, "text");
            if (!text.isEmpty()) sb.append(clean(text)).append("\n\n");
        }
    }

    private static final Pattern FRONT_TITLE = Pattern.compile("(?m)^\\s*title:\\s*[\"']?(.+?)[\"']?\\s*$");

    private void markdown(ResourceManager rm, String folder) throws IOException {
        Map<ResourceLocation, Resource> res = rm.listResources(folder, rl -> rl.getPath().endsWith(".md"));
        for (var e : res.entrySet()) {
            String text = read(e.getValue());
            String title = e.getKey().getPath().substring(e.getKey().getPath().lastIndexOf('/') + 1).replace(".md", "");
            if (text.startsWith("---")) {
                int end = text.indexOf("\n---", 3);
                if (end > 0) {
                    Matcher m = FRONT_TITLE.matcher(text.substring(0, end));
                    if (m.find()) title = m.group(1);
                    text = text.substring(end + 4);
                }
            }
            // Drop MDX-style component tags but keep their text content.
            text = text.replaceAll("<[A-Za-z][^>]{0,200}/>", "").replaceAll("</?[A-Za-z][^>]{0,200}>", "");
            add("guide:" + e.getKey(), "guide:" + e.getKey().getNamespace(), e.getKey().getNamespace(), title, text);
        }
    }

    private static final Pattern INTERESTING_KEY = Pattern.compile(".*(tooltip|desc|description|info|guide|ponder|hint|lore|jei|tutorial|summary).*");

    private void lang(ResourceManager rm) throws IOException {
        Map<ResourceLocation, List<Resource>> res = rm.listResourceStacks("lang", rl -> rl.getPath().equals("lang/en_us.json"));
        for (var e : res.entrySet()) {
            String mod = e.getKey().getNamespace();
            if (mod.equals("minecraft") || mod.equals("realms")) continue;
            Map<String, List<String>> groups = new LinkedHashMap<>();
            for (Resource r : e.getValue()) {
                JsonObject o = parse(r);
                if (o == null) continue;
                for (var kv : o.entrySet()) {
                    String key = kv.getKey();
                    if (!kv.getValue().isJsonPrimitive() || !INTERESTING_KEY.matcher(key.toLowerCase(Locale.ROOT)).matches()) continue;
                    int cut = key.lastIndexOf('.');
                    String group = cut > 0 ? key.substring(0, cut) : key;
                    groups.computeIfAbsent(group, g -> new ArrayList<>()).add(MC_FORMAT.matcher(kv.getValue().getAsString()).replaceAll(""));
                }
            }
            for (var g : groups.entrySet()) {
                String title = g.getKey();
                // Ponder scenes and item descriptions read better with the subject's display name.
                String subject = Language.getInstance().getOrDefault(title.replace(".tooltip", "").replace(".description", ""), "");
                if (!subject.isEmpty() && !subject.equals(title)) title = subject + " (" + g.getKey() + ")";
                add("lang:" + mod + ":" + g.getKey(), "lang:" + mod, mod, title, String.join("\n", g.getValue()));
            }
        }
    }

    private static final Pattern SNBT_STRING = Pattern.compile("(?m)^\\s*([a-z_.0-9A-F]+):\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern QUEST_ITEM = Pattern.compile("\\bitem:\\s*(?:\\{[^}]*?\\bid:\\s*)?\"([a-z0-9_.-]+:[a-z0-9_/.-]+)\"");
    private static final Pattern SNBT_LIST_STRING = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"");

    private void ftbQuests(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return;
        // Newer FTB Quests keep text in lang files keyed by quest id; older versions inline it.
        Map<String, String> lang = new HashMap<>();
        Path langFile = dir.resolve("quests/lang/en_us.snbt");
        if (Files.isRegularFile(langFile)) readQuestLang(Files.readString(langFile, StandardCharsets.UTF_8), lang);
        Path langDir = dir.resolve("quests/lang/en_us");
        if (Files.isDirectory(langDir)) {
            try (Stream<Path> s = Files.walk(langDir, 3)) {
                for (Path p : s.filter(x -> x.toString().endsWith(".snbt")).toList()) readQuestLang(Files.readString(p, StandardCharsets.UTF_8), lang);
            }
        }
        List<Path> files;
        try (Stream<Path> s = Files.walk(dir.resolve("quests"), 3)) {
            files = s.filter(p -> p.toString().endsWith(".snbt") && p.getParent().getFileName().toString().equals("chapters")).toList();
        } catch (IOException e) {
            return;
        }
        for (Path f : files) {
            String snbt = Files.readString(f, StandardCharsets.UTF_8);
            StringBuilder sb = new StringBuilder();
            String chapterTitle = f.getFileName().toString().replace(".snbt", "");
            Matcher m = SNBT_STRING.matcher(snbt);
            while (m.find()) {
                String key = m.group(1), val = unescape(m.group(2));
                switch (key) {
                    case "title" -> sb.append("\n# ").append(val).append('\n');
                    case "subtitle", "text" -> sb.append(val).append('\n');
                    case "id" -> {
                        String t = lang.get("quest." + val + ".title");
                        if (t != null) sb.append("\n# ").append(t).append('\n');
                        String sub = lang.get("quest." + val + ".quest_subtitle");
                        if (sub != null) sb.append(sub).append('\n');
                        String desc = lang.get("quest." + val + ".quest_desc");
                        if (desc != null) sb.append(desc).append('\n');
                        String ch = lang.get("chapter." + val + ".title");
                        if (ch != null) chapterTitle = ch;
                    }
                    default -> { }
                }
            }
            // Task items, inline ({ item: "a:b" }) or nested (item: { id: "a:b" }).
            Matcher im = QUEST_ITEM.matcher(snbt);
            while (im.find()) sb.append("[needs item ").append(im.group(1)).append("]\n");
            // Inline multi-line descriptions: description: ["...", "..."]
            int di = snbt.indexOf("description: [");
            while (di >= 0) {
                int end = snbt.indexOf(']', di);
                if (end < 0) break;
                Matcher lm = SNBT_LIST_STRING.matcher(snbt.substring(di, end));
                while (lm.find()) sb.append(unescape(lm.group(1))).append('\n');
                di = snbt.indexOf("description: [", end);
            }
            add("ftbquests:" + f.getFileName(), "ftbquests", "ftbquests", "Quests: " + chapterTitle, MC_FORMAT.matcher(sb.toString()).replaceAll("").replaceAll("&[0-9a-fk-or]", ""));
        }
    }

    private static final Pattern SNBT_LIST = Pattern.compile("(?m)^\\s*([a-z_.0-9A-F]+):\\s*\\[(.*?)\\]\\s*$", Pattern.DOTALL);

    /** FTB Quests lang file: key: "text" or key: ["line", "line"]; values may be JSON text components. */
    static void readQuestLang(String snbt, Map<String, String> out) {
        Matcher m = SNBT_STRING.matcher(snbt);
        while (m.find()) out.put(m.group(1), questText(unescape(m.group(2))));
        Matcher l = SNBT_LIST.matcher(snbt);
        while (l.find()) {
            StringBuilder sb = new StringBuilder();
            Matcher lm = SNBT_LIST_STRING.matcher(l.group(2));
            while (lm.find()) {
                String line = questText(unescape(lm.group(1)));
                if (line.startsWith("{@pagebreak}")) continue;
                sb.append(line).append('\n');
            }
            out.put(l.group(1), sb.toString().strip());
        }
    }

    /** Flattens a JSON text component ("[{\"text\": ...}]" or "{...}") to plain text; other strings pass through. */
    static String questText(String s) {
        String t = s.strip();
        if (!(t.startsWith("[") || t.startsWith("{")) || !t.contains("\"text\"")) return s;
        try {
            StringBuilder sb = new StringBuilder();
            flatten(com.google.gson.JsonParser.parseString(t), sb);
            return sb.toString();
        } catch (RuntimeException e) {
            return s;
        }
    }

    private static void flatten(com.google.gson.JsonElement e, StringBuilder sb) {
        if (e.isJsonPrimitive()) sb.append(e.getAsString());
        else if (e.isJsonArray()) e.getAsJsonArray().forEach(x -> flatten(x, sb));
        else if (e.isJsonObject()) {
            var o = e.getAsJsonObject();
            if (o.has("text")) sb.append(o.get("text").getAsString());
            if (o.has("translate")) sb.append(Language.getInstance().getOrDefault(o.get("translate").getAsString()));
            if (o.has("extra")) flatten(o.get("extra"), sb);
        }
    }

    private static String unescape(String s) {
        return s.replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\");
    }

    private static JsonObject parse(Resource r) {
        try {
            JsonElement e = JsonParser.parseString(read(r));
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }

    // ---- search ------------------------------------------------------------------------------------------------

    public record Hit(Doc doc, double score, String snippet) {}

    public List<Hit> search(String query, String sourcePrefix, int limit) {
        String[] terms = query.toLowerCase(Locale.ROOT).trim().split("\\s+");
        List<Hit> hits = new ArrayList<>();
        for (Doc d : docs) {
            if (sourcePrefix != null && !d.source().startsWith(sourcePrefix) && !d.mod().equals(sourcePrefix)) continue;
            String title = d.title().toLowerCase(Locale.ROOT);
            String text = d.text().toLowerCase(Locale.ROOT);
            double score = 0;
            int firstPos = -1;
            boolean all = true;
            for (String t : terms) {
                if (t.isEmpty()) continue;
                boolean inTitle = title.contains(t);
                int pos = text.indexOf(t);
                if (!inTitle && pos < 0) {
                    all = false;
                    continue;
                }
                score += inTitle ? 5 : 0;
                if (pos >= 0) {
                    score += 1 + Math.min(3, count(text, t) * 0.3);
                    if (firstPos < 0 || pos < firstPos) firstPos = pos;
                }
            }
            if (score == 0) continue;
            if (all) score *= 2;
            // Prefer real guide pages over one-line lang groups.
            if (d.source().startsWith("lang:")) score *= 0.6;
            hits.add(new Hit(d, score, snippet(d.text(), firstPos)));
        }
        hits.sort((a, b) -> Double.compare(b.score(), a.score()));
        return hits.size() > limit ? hits.subList(0, limit) : hits;
    }

    private static int count(String text, String t) {
        int n = 0;
        for (int i = text.indexOf(t); i >= 0 && n < 50; i = text.indexOf(t, i + t.length())) n++;
        return n;
    }

    private static String snippet(String text, int pos) {
        if (text.isEmpty()) return "";
        int start = Math.max(0, (pos < 0 ? 0 : pos) - 80);
        int end = Math.min(text.length(), start + 240);
        String s = text.substring(start, end).replace('\n', ' ');
        return (start > 0 ? "…" : "") + s + (end < text.length() ? "…" : "");
    }

    public JsonObject toJson(Doc d, int offset, int maxChars) {
        JsonObject o = new JsonObject();
        o.addProperty("id", d.id());
        o.addProperty("title", d.title());
        o.addProperty("source", d.source());
        int from = Math.min(Math.max(0, offset), d.text().length());
        int to = Math.min(d.text().length(), from + maxChars);
        o.addProperty("text", d.text().substring(from, to));
        if (to < d.text().length()) o.addProperty("next_offset", to);
        o.addProperty("total_chars", d.text().length());
        return o;
    }
}

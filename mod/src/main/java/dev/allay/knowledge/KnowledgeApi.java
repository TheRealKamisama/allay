package dev.allay.knowledge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.api.Ctx;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.server.packs.resources.ResourceManager;
import net.neoforged.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;

/** knowledge.*: search the modpack's guide books, quest books, guides and explanatory lang text. */
public final class KnowledgeApi {
    private KnowledgeApi() {}

    /** The client sets this: its own resources plus, in singleplayer, the integrated server's data. */
    public static volatile @Nullable Supplier<List<ResourceManager>> clientManagers;

    private static volatile @Nullable CompletableFuture<KnowledgeIndex> clientIndex;
    private static volatile @Nullable CompletableFuture<KnowledgeIndex> serverIndex;

    public static void invalidateClient() {
        clientIndex = null;
    }

    public static void invalidateServer() {
        serverIndex = null;
    }

    private static synchronized CompletableFuture<KnowledgeIndex> index(Ctx c) {
        if (c.isServerSide()) {
            if (serverIndex == null) {
                List<ResourceManager> rms = List.of(c.server().getResourceManager());
                serverIndex = CompletableFuture.supplyAsync(() -> KnowledgeIndex.build(rms, FMLPaths.CONFIGDIR.get()));
            }
            return serverIndex;
        }
        if (clientIndex == null) {
            Supplier<List<ResourceManager>> s = clientManagers;
            List<ResourceManager> rms = s == null ? List.of() : new ArrayList<>(s.get());
            clientIndex = CompletableFuture.supplyAsync(() -> KnowledgeIndex.build(rms, FMLPaths.CONFIGDIR.get()));
        }
        return clientIndex;
    }

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("knowledge.search")
                .desc("Search the modpack's own documentation: guide books (Patchouli, Modonomicon), GuideME/AE2 guides, quest "
                        + "books (FTB Quests), Ponder scene text and item descriptions. Use it to learn how a modded machine "
                        + "or mechanic works before trying it. Returns ids for knowledge_read.")
                .params(Schema.object()
                        .req("query", Schema.str(), "Words to look for, e.g. 'energy conduit' or 'mekanism enrichment'")
                        .opt("source", Schema.str(), "Only this source prefix or mod id, e.g. 'patchouli', 'ftbquests', 'create'")
                        .opt("limit", Schema.integer(1, 30, 8), "Max results"))
                .handler(c -> index(c).thenApply(idx -> {
                    JsonArray arr = new JsonArray();
                    for (KnowledgeIndex.Hit h : idx.search(c.p().str("query"), c.p().optStr("source"), c.p().integer("limit", 8, 1, 30))) {
                        arr.add(Json.obj("id", h.doc().id(), "title", h.doc().title(), "source", h.doc().source(), "snippet", h.snippet()));
                    }
                    JsonObject o = Json.obj("results", arr);
                    if (arr.isEmpty() && idx.docs().isEmpty()) o.addProperty("note", "no documentation found in this modpack");
                    return o;
                })));

        r.register(RpcMethod.<Ctx>builder("knowledge.read")
                .desc("Read a documentation entry found with knowledge_search. Long entries are paged: pass next_offset.")
                .params(Schema.object()
                        .req("id", Schema.str(), "Entry id")
                        .opt("offset", Schema.integer(0, 10_000_000, 0), "Character offset")
                        .opt("max_chars", Schema.integer(200, 12000, 4000), "Max characters to return"))
                .handler(c -> index(c).thenApply(idx -> {
                    KnowledgeIndex.Doc d = idx.get(c.p().str("id"));
                    if (d == null) throw RpcException.invalidParams("unknown entry id (use knowledge_search)");
                    return idx.toJson(d, c.p().integer("offset", 0, 0, 10_000_000), c.p().integer("max_chars", 4000, 200, 12000));
                })));

        r.register(RpcMethod.<Ctx>builder("knowledge.sources")
                .desc("What documentation the modpack has (entries per source), and rebuild=true to re-index after changes.")
                .params(Schema.object().opt("rebuild", Schema.bool(false), "Rebuild the index"))
                .handler(c -> {
                    if (c.p().bool("rebuild", false)) {
                        if (c.isServerSide()) invalidateServer();
                        else invalidateClient();
                    }
                    return index(c).thenApply(idx -> Json.obj("sources", Json.toTree(idx.sourceCounts()), "total", idx.docs().size()));
                }));
    }
}

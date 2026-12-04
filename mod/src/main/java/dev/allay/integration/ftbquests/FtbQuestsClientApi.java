package dev.allay.integration.ftbquests;

import static dev.allay.integration.Reflect.call;
import static dev.allay.integration.Reflect.get;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.allay.api.Ctx;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcException;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import dev.allay.bridge.Scope;
import dev.allay.integration.Reflect;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/**
 * quests.*: FTB Quests progress for the local player, read from the client's synced quest file (no GUI needed).
 * Only registered when FTB Quests is loaded; every FTB Quests type is reached through reflection.
 */
public final class FtbQuestsClientApi {
    private FtbQuestsClientApi() {}

    private static final String STATUS_HELP = "Status: completed (and claimable when rewards are waiting), in_progress, "
            + "available (dependencies done), locked. Quest and task ids are FTB Quests hex ids.";

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("quests.chapters")
                .need(RpcMethod.Need.CLIENT)
                .desc("FTB Quests chapters with progress: how many quests are completed, available to work on, and "
                        + "waiting for reward claims. Start here, then quests.list for one chapter.")
                .handler(c -> chapters()));

        r.register(RpcMethod.<Ctx>builder("quests.list")
                .need(RpcMethod.Need.CLIENT)
                .desc("Quests of one chapter (or of all chapters) with status, tasks (progress/max, item ids) and rewards. "
                        + "Default filter 'open' = available, in progress or claimable: what to work on now. " + STATUS_HELP)
                .params(Schema.object()
                        .opt("chapter", Schema.str(), "Chapter id or title substring (default: all chapters)")
                        .opt("status", Schema.choice("open", "open", "available", "claimable", "completed", "locked", "all"), "Filter")
                        .opt("limit", Schema.integer(1, 200, 30), "Max quests"))
                .handler(FtbQuestsClientApi::list));

        r.register(RpcMethod.<Ctx>builder("quests.get")
                .need(RpcMethod.Need.CLIENT)
                .desc("One quest in full: description text, dependencies, tasks with progress, rewards. " + STATUS_HELP)
                .params(Schema.object().req("id", Schema.str(), "Quest id"))
                .handler(c -> quest(find(c.p().str("id"), "quest"), true)));

        r.register(RpcMethod.<Ctx>builder("quests.claim")
                .scope(Scope.ACT)
                .need(RpcMethod.Need.CLIENT)
                .desc("Claim the unclaimed rewards of a completed quest (or of every completed quest with all=true), "
                        + "like pressing the reward buttons. Choice rewards that need a selection are skipped and listed.")
                .params(Schema.object()
                        .opt("id", Schema.str(), "Quest id")
                        .opt("all", Schema.bool(false), "Claim everything claimable"))
                .handler(FtbQuestsClientApi::claim));

        r.register(RpcMethod.<Ctx>builder("quests.submit")
                .scope(Scope.ACT)
                .need(RpcMethod.Need.CLIENT)
                .desc("Submit a task: ticks a checkmark task, or hands in items for tasks that consume them (the items "
                        + "must be in the inventory). Item tasks that don't consume items complete by themselves.")
                .params(Schema.object().req("task", Schema.str(), "Task id"))
                .handler(c -> {
                    Object task = find(c.p().str("task"), "task");
                    Object quest = get(task, "getQuest");
                    if (!(boolean) call(team(), "canStartTasks", quest)) throw RpcException.failed("locked", "the quest's dependencies are not complete");
                    send("dev.ftb.mods.ftbquests.net.SubmitTaskMessage", new Class<?>[] {long.class}, id(task));
                    return Json.obj("submitted", code(task), "note", "check quests.get in a moment for the new progress");
                }));
    }

    // ---- reads ---------------------------------------------------------------------------------------------

    static Object file() {
        Object f = Reflect.field(Reflect.cls("dev.ftb.mods.ftbquests.client.ClientQuestFile"), "INSTANCE");
        if (f == null) throw RpcException.unavailable("the quest book has not been synced yet (join a world first)");
        return f;
    }

    static Object team() {
        Object t = Reflect.field(file(), "selfTeamData");
        if (t == null) throw RpcException.unavailable("no quest team data yet");
        return t;
    }

    static UUID self() {
        var p = Minecraft.getInstance().player;
        if (p == null) throw RpcException.unavailable("no player");
        return p.getUUID();
    }

    static long id(Object questObject) {
        return (long) call(questObject, "getId");
    }

    static String code(Object questObject) {
        return (String) call(questObject, "getCodeString");
    }

    static String title(Object questObject) {
        Component t = get(questObject, "getTitle");
        return clean(t.getString());
    }

    static String clean(String s) {
        return s.replaceAll("(?i)[§&][0-9a-fk-or]", "").strip();
    }

    static List<Object> chaptersRaw() {
        return new ArrayList<>(get(file(), "getAllChapters"));
    }

    static List<Object> questsOf(Object chapter) {
        return new ArrayList<>(get(chapter, "getQuests"));
    }

    static String status(Object quest, Object team) {
        if ((boolean) call(team, "isCompleted", quest)) return (boolean) call(team, "hasUnclaimedRewards", self(), quest) ? "claimable" : "completed";
        if (!(boolean) call(team, "canStartTasks", quest)) return "locked";
        return (boolean) call(team, "isStarted", quest) ? "in_progress" : "available";
    }

    static JsonObject chapters() {
        Object team = team();
        JsonArray out = new JsonArray();
        for (Object ch : chaptersRaw()) {
            if (!(boolean) call(ch, "isVisible", team)) continue;
            int total = 0, done = 0, open = 0, claim = 0;
            for (Object q : questsOf(ch)) {
                if (!(boolean) call(q, "isVisible", team)) continue;
                total++;
                switch (status(q, team)) {
                    case "completed" -> done++;
                    case "claimable" -> {
                        done++;
                        claim++;
                    }
                    case "available", "in_progress" -> open++;
                    default -> { }
                }
            }
            JsonObject o = Json.obj("id", code(ch), "title", title(ch), "quests", total, "completed", done, "open", open);
            if (claim > 0) o.addProperty("claimable", claim);
            out.add(o);
        }
        return Json.obj("chapters", out, "locked_team", call(team, "isLocked"));
    }

    static JsonObject list(Ctx c) {
        String filter = c.p().optStr("chapter");
        String want = c.p().str("status", "open");
        int limit = c.p().integer("limit", 30);
        Object team = team();
        JsonArray out = new JsonArray();
        int matched = 0;
        for (Object ch : chaptersRaw()) {
            if (filter != null && !code(ch).equalsIgnoreCase(filter) && !title(ch).toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT))) continue;
            for (Object q : questsOf(ch)) {
                if (!(boolean) call(q, "isVisible", team)) continue;
                String st = status(q, team);
                boolean keep = switch (want) {
                    case "all" -> true;
                    case "open" -> st.equals("available") || st.equals("in_progress") || st.equals("claimable");
                    case "available" -> st.equals("available") || st.equals("in_progress");
                    default -> st.equals(want);
                };
                if (!keep) continue;
                matched++;
                if (out.size() < limit) {
                    JsonObject o = quest(q, false);
                    if (filter == null) o.addProperty("chapter", title(ch));
                    out.add(o);
                }
            }
        }
        JsonObject res = Json.obj("quests", out, "matched", matched);
        if (matched > out.size()) res.addProperty("truncated", true);
        return res;
    }

    static JsonObject quest(Object q, boolean detail) {
        Object team = team();
        UUID me = self();
        JsonObject o = Json.obj("id", code(q), "title", title(q), "status", status(q, team));
        Component sub = get(q, "getSubtitle");
        if (sub != null && !sub.getString().isBlank()) o.addProperty("subtitle", clean(sub.getString()));
        if ((boolean) call(q, "isOptional")) o.addProperty("optional", true);
        boolean hidden = (boolean) call(q, "hideDetailsUntilStartable") && !(boolean) call(team, "canStartTasks", q);
        JsonArray tasks = new JsonArray();
        for (Object t : (List<?>) get(q, "getTasksAsList")) {
            JsonObject to = Json.obj("id", code(t), "title", hidden ? "?" : title(t));
            Object type = get(t, "getType");
            String typeId = String.valueOf(call(type, "getTypeId"));
            to.addProperty("type", typeId.replace("ftbquests:", ""));
            long max = (long) call(t, "getMaxProgress");
            long progress = (long) call(team, "getProgress", t);
            to.addProperty("progress", progress);
            to.addProperty("max", max);
            if (progress >= max) to.addProperty("done", true);
            if (typeId.endsWith(":item")) {
                ItemStack stack = get(t, "getItemStack");
                if (stack != null && !stack.isEmpty()) to.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                if ((boolean) call(t, "consumesResources")) to.addProperty("consumes_items", true);
            }
            if (typeId.endsWith(":checkmark") || (boolean) call(t, "consumesResources")) to.addProperty("needs_submit", true);
            tasks.add(to);
        }
        o.add("tasks", tasks);
        JsonArray rewards = new JsonArray();
        for (Object rw : (java.util.Collection<?>) get(q, "getRewards")) {
            JsonObject ro = Json.obj("id", code(rw), "title", title(rw));
            Object type = get(rw, "getType");
            ro.addProperty("type", String.valueOf(call(type, "getTypeId")).replace("ftbquests:", ""));
            if ((boolean) call(team, "isRewardClaimed", me, rw)) ro.addProperty("claimed", true);
            rewards.add(ro);
        }
        if (!rewards.isEmpty()) o.add("rewards", rewards);
        if (detail) {
            JsonArray deps = new JsonArray();
            ((java.util.stream.Stream<?>) call(q, "streamDependencies")).forEach(d ->
                    deps.add(Json.obj("id", code(d), "title", title(d), "completed", call(team, "isCompleted", d))));
            if (!deps.isEmpty()) o.add("dependencies", deps);
            StringBuilder sb = new StringBuilder();
            for (Component line : (List<Component>) get(q, "getDescription")) {
                String s = line.getString();
                if (s.startsWith("{@pagebreak}") || s.startsWith("{image:")) continue;
                sb.append(clean(s)).append('\n');
            }
            if (!sb.isEmpty()) o.addProperty("description", sb.toString().strip());
            o.addProperty("chapter", title(get(q, "getChapter")));
        }
        return o;
    }

    /** Finds a quest, task or reward by its hex code (with or without a leading '#'). */
    static Object find(String idText, String kind) {
        String want = idText.startsWith("#") ? idText.substring(1) : idText;
        for (Object ch : chaptersRaw()) {
            for (Object q : questsOf(ch)) {
                if (kind.equals("quest") && code(q).equalsIgnoreCase(want)) return q;
                if (kind.equals("task")) {
                    for (Object t : (List<?>) get(q, "getTasksAsList")) if (code(t).equalsIgnoreCase(want)) return t;
                }
            }
        }
        throw RpcException.invalidParams("no " + kind + " with id " + idText);
    }

    // ---- actions -------------------------------------------------------------------------------------------

    static JsonObject claim(Ctx c) {
        Object team = team();
        UUID me = self();
        List<Object> quests = new ArrayList<>();
        if (c.p().bool("all", false)) {
            for (Object ch : chaptersRaw()) for (Object q : questsOf(ch)) if (status(q, team).equals("claimable")) quests.add(q);
        } else {
            String id = c.p().optStr("id");
            if (id == null) throw RpcException.invalidParams("give a quest id or all=true");
            Object q = find(id, "quest");
            if (!(boolean) call(team, "isCompleted", q)) throw RpcException.failed("not_completed", "the quest is not completed yet");
            quests.add(q);
        }
        JsonArray claimed = new JsonArray();
        JsonArray skipped = new JsonArray();
        for (Object q : quests) {
            for (Object rw : (java.util.Collection<?>) get(q, "getRewards")) {
                if ((boolean) call(team, "isRewardClaimed", me, rw) || (boolean) call(team, "isRewardBlocked", rw)) continue;
                String type = String.valueOf(call(get(rw, "getType"), "getTypeId"));
                if (type.endsWith(":choice")) {
                    skipped.add(title(q) + ": " + title(rw) + " (choice reward: open the quest book to pick)");
                    continue;
                }
                send("dev.ftb.mods.ftbquests.net.ClaimRewardMessage", new Class<?>[] {long.class, boolean.class}, id(rw), true);
                claimed.add(title(q) + ": " + title(rw));
            }
        }
        JsonObject o = Json.obj("claimed", claimed);
        if (!skipped.isEmpty()) o.add("skipped", skipped);
        return o;
    }

    private static void send(String messageClass, Class<?>[] types, Object... args) {
        try {
            Object msg = Reflect.cls(messageClass).getConstructor(types).newInstance(args);
            net.neoforged.neoforge.network.PacketDistributor.sendToServer((CustomPacketPayload) msg);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot build " + messageClass + ": " + e, e);
        }
    }

    static @Nullable String safe(Object o) {
        return o == null ? null : o.toString();
    }
}

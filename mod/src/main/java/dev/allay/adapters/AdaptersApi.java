package dev.allay.adapters;

import com.google.gson.JsonArray;
import dev.allay.api.Ctx;
import dev.allay.bridge.Json;
import dev.allay.bridge.RpcMethod;
import dev.allay.bridge.RpcRegistry;
import dev.allay.bridge.Schema;
import net.neoforged.fml.loading.FMLPaths;

/** adapters.*: list and reload the data-driven machine adapters. */
public final class AdaptersApi {
    private AdaptersApi() {}

    public static void register(RpcRegistry<Ctx> r) {
        r.register(RpcMethod.<Ctx>builder("adapters.list")
                .need(RpcMethod.Need.NONE)
                .desc("Machine adapters in use: which blocks/menus get named slots, values and notes in menu_get and "
                        + "world_inspect. Add your own as JSON in config/allaymcp/adapters/ (see the README), then reload=true.")
                .params(Schema.object().opt("reload", Schema.bool(false), "Re-read the adapter files first"))
                .handler(c -> {
                    if (c.p().bool("reload", false)) Adapters.reload(FMLPaths.CONFIGDIR.get());
                    JsonArray arr = new JsonArray();
                    for (Adapters.Adapter a : Adapters.all()) {
                        arr.add(Json.obj("id", a.id(), "blocks", Json.strings(a.blocks()), "menus", Json.strings(a.menus()), "origin", a.origin()));
                    }
                    var o = Json.obj("adapters", arr);
                    if (!Adapters.errors().isEmpty()) o.add("errors", Json.strings(Adapters.errors()));
                    return o;
                }));
    }
}

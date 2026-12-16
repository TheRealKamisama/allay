# Allay bridge protocol (v1)

The Allay mod exposes a **WebSocket JSON-RPC 2.0** endpoint. The `allay-mcp` Node server is the reference
client, but anything that speaks WebSocket + JSON-RPC can use it.

## Transport

| | Client bridge (in the game client) | Server bridge (dedicated server) |
|---|---|---|
| Default URL | `ws://127.0.0.1:25580/allay` | `ws://127.0.0.1:25581/allay` |
| Token file | `<game dir>/config/allaymcp/client-token.txt` | `<server dir>/config/allaymcp/tokens.json` |
| Enabled by default | yes | yes (loopback only) |

* Authentication happens on the HTTP upgrade: `Authorization: Bearer <token>`. Missing or wrong tokens get
  `401` and the socket is never opened. Tokens are compared in constant time.
* The bind address defaults to `127.0.0.1`. Exposing a bridge on another interface is an explicit config change;
  put it behind TLS (e.g. a reverse proxy) when doing so.
* Text frames only, one JSON-RPC message per frame. Inbound frames are capped (default 256 KiB).

## Session start

1. `rpc.hello` → `{ protocol, mod_version, minecraft, side, mode, scopes, player, features }`
   * `side`: `"client"` or `"server"`.
   * `mode`: `"client_only"` (remote server without Allay), `"client_tunnel"` (remote server runs Allay),
     `"singleplayer"` (integrated server reachable directly), `"server"` (server bridge).
2. `rpc.describe` → `{ methods: [{ name, description, scope, params, long, allowed }] }`.
   `params` is a JSON Schema object. `allowed` is false when the session lacks the method's scope or the
   current mode cannot serve it (the reason is in `unavailable`).

`allay-mcp` turns every allowed method into an MCP tool (`world.block` → tool `world_block`).

## Scopes

| Scope | Grants |
|---|---|
| `read` | Observation: world, inventory, recipes, screens, knowledge |
| `act` | Actions a normal player could take: move, mine, place, use, menus, chat |
| `build` | Multi-block helpers (blueprint placement) |
| `bot` | Spawning/controlling server-side bot players |
| `admin` | Commands, teleport, creative-style edits; on servers only for operators |

The effective scopes of a session are the token's scopes; for tunnelled calls they are intersected with
what the server grants that player (`tunnel.player_scopes` / `tunnel.op_scopes` in the server config).

## Client→server tunnel

When both the client and the server run Allay, the client forwards methods that need the server (`need: server`:
`bot.*`, `world.inspect`, `world.containers`, `entity.inspect`, `admin.command`) over an **optional** custom
payload `allaymcp:rpc` on the game connection. Each payload carries one JSON-RPC message as a string: requests
from the client, and responses and `event` notifications from the server.

* There is no token: the game connection already identifies the player. The server opens one session per player
  with principal `tunnel:<name>` and the scopes its config grants (players vs operators). If the player's operator
  status changes, the session is rebuilt with the new grant.
* Tunnelled calls act as the player by default. They may name a bot with `actor`; acting as another real player
  still needs `admin`. `admin.command` always runs with the player's own permission level.
* Cancelling a forwarded call sends `rpc.cancel` through the tunnel. Server events reach local sessions as
  `server.<type>`.
* Messages are capped at 2,000,000 characters (NeoForge splits large payloads). A larger response becomes an
  error that asks for less data.

## Messages

Requests/responses are plain JSON-RPC 2.0. Server → client notifications:

```json
{"jsonrpc":"2.0","method":"event","params":{"type":"chat","tick":1234,"data":{...}}}
```

Event types: `chat` (always tagged `untrusted: true`), `chat_to_bot`, `damage`, `death`, `menu_open`, `menu_close`,
`task_done`, `task_failed`, `guard_done` (the report of a fight `combat.guard` fought by itself, with its `cause`), `disconnect`.
`damage` names the `attacker` when there is one: an entity type, or `player <name>`. Events are also buffered server-side and retrievable with
`events.poll`.

Client `chat` events carry `text` (the whole line as shown), `body` (the message alone, when it differs), `from` (the
sender's profile name), `kind` (`chat`, `whisper`, `team`, `say`, `emote`,
`system`), `seq`, `sender_trust` (`trusted`, `untrusted`, `ignored` or `system`, from the `[chat]` section of the client
config) and `addressed: true` when the message is a whisper or names the player or one of its `call_names`. A bot
reports messages addressed to it as `chat_to_bot` (with `bot`), using the server config's `[bot_chat]` lists. The MCP
server appends addressed messages to the next tool result as a `MESSAGES` line.

### Images

A result with an `image` object (`{"data": <base64>, "mime": "image/jpeg"|"image/png"}`, from `screen.screenshot`) is
returned by the MCP server as an MCP image content block followed by the rest of the result as JSON text.

### Long-running actions

Methods flagged `long` (e.g. `action.move_to`, `action.mine`) resolve when the action finishes. They accept
`timeout_s`. `action.stop` cancels the actor's current task; the pending call then fails with `-32005`.

`combat.fight` is different: after `report_after_s` it answers with an interim report (`outcome: "fighting"`) while the
fight goes on. `combat.status` waits for more, `combat.adjust` changes the running fight, `action.stop` or any other
action ends it.

## Errors

| Code | Meaning |
|---|---|
| -32700 / -32600 / -32601 / -32602 | JSON-RPC parse / invalid request / unknown method / invalid params |
| -32001 | Forbidden: missing scope |
| -32002 | Rate limited |
| -32003 | Unavailable in this mode (e.g. needs the server-side mod, no world loaded) |
| -32004 | Timed out |
| -32005 | Cancelled |
| -32010 | Action failed (out of reach, path not found, block unbreakable, ...) |
| -32000 | Internal error |

`error.data` may carry structured detail (e.g. `{ "reason": "out_of_reach", "distance": 6.2 }`).

## Common shapes

* Position: `{ "x": 0, "y": 64, "z": 0 }` (integers for blocks, doubles for entities).
* Item stack: `{ "id": "minecraft:iron_ingot", "count": 3, "name": "Iron Ingot", "components": {...}? }`.
* Block: `{ "id": "mekanism:metallurgic_infuser", "pos": {...}, "state": { "facing": "north", "active": "true" } }`.
* Recipe: `{ "id", "type", "ingredients": [[...options]], "result": item, "data": <the mod's own recipe JSON> }`.
  `data` is produced by the recipe's own serializer codec, so it covers modded recipe fields (mana cost,
  processing time, fluids, chemicals, ...) without per-mod code.

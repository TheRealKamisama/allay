package dev.allay.bridge;

import com.google.gson.JsonElement;
import org.jetbrains.annotations.Nullable;

/** An error reported to the bridge client as a JSON-RPC error object. Codes are listed in docs/protocol.md. */
public class RpcException extends RuntimeException {
    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL = -32000;
    public static final int FORBIDDEN = -32001;
    public static final int RATE_LIMITED = -32002;
    public static final int UNAVAILABLE = -32003;
    public static final int TIMEOUT = -32004;
    public static final int CANCELLED = -32005;
    public static final int ACTION_FAILED = -32010;

    private final int code;
    private final @Nullable JsonElement data;

    public RpcException(int code, String message) {
        this(code, message, null);
    }

    public RpcException(int code, String message, @Nullable JsonElement data) {
        super(message, null, false, false);
        this.code = code;
        this.data = data;
    }

    public int code() {
        return code;
    }

    public @Nullable JsonElement data() {
        return data;
    }

    public static RpcException invalidParams(String message) {
        return new RpcException(INVALID_PARAMS, message);
    }

    public static RpcException unavailable(String message) {
        return new RpcException(UNAVAILABLE, message);
    }

    public static RpcException failed(String message) {
        return new RpcException(ACTION_FAILED, message);
    }

    /** Action failure with a machine-readable reason, e.g. {@code failed("out_of_reach", "Block is 6.2m away")}. */
    public static RpcException failed(String reason, String message) {
        var data = new com.google.gson.JsonObject();
        data.addProperty("reason", reason);
        return new RpcException(ACTION_FAILED, message, data);
    }

    /** Action failure with a reason and more machine-readable detail (merged into {@code data}). */
    public static RpcException failed(String reason, String message, com.google.gson.JsonObject detail) {
        var data = detail.deepCopy();
        data.addProperty("reason", reason);
        return new RpcException(ACTION_FAILED, message, data);
    }
}

package dev.allay.bridge;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/** Ordered set of methods a bridge serves. Thread-safe for reads after registration. */
public final class RpcRegistry<C> {
    private final Map<String, RpcMethod<C>> methods = new LinkedHashMap<>();

    public synchronized RpcRegistry<C> register(RpcMethod<C> method) {
        if (methods.putIfAbsent(method.name(), method) != null) {
            throw new IllegalStateException("duplicate bridge method " + method.name());
        }
        return this;
    }

    public synchronized @Nullable RpcMethod<C> get(String name) {
        return methods.get(name);
    }

    public synchronized Collection<RpcMethod<C>> all() {
        return Collections.unmodifiableCollection(new java.util.ArrayList<>(methods.values()));
    }
}

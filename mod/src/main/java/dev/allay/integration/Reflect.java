package dev.allay.integration;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jetbrains.annotations.Nullable;

/**
 * Minimal reflective calls for optional integrations, so Allay never needs another mod at compile time.
 * Methods are matched by name and argument types (boxed primitives accepted) and cached per class.
 */
public final class Reflect {
    private static final Map<String, Method> CACHE = new ConcurrentHashMap<>();

    private Reflect() {}

    public static Object call(Object target, String name, Object... args) {
        Class<?> c = target instanceof Class<?> k ? k : target.getClass();
        Object receiver = target instanceof Class<?> ? null : target;
        StringBuilder key = new StringBuilder(c.getName()).append('#').append(name);
        for (Object a : args) key.append(',').append(a == null ? "null" : a.getClass().getName());
        Method m = CACHE.computeIfAbsent(key.toString(), k -> find(c, name, args));
        try {
            return m.invoke(receiver, args);
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException(c.getSimpleName() + "." + name + " failed: " + cause, cause);
        }
    }

    @SuppressWarnings("unchecked")
    public static <T> T get(Object target, String name, Object... args) {
        return (T) call(target, name, args);
    }

    public static @Nullable Object field(Object target, String name) {
        Class<?> c = target instanceof Class<?> k ? k : target.getClass();
        try {
            return c.getField(name).get(target instanceof Class<?> ? null : target);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    public static Class<?> cls(String name) {
        try {
            return Class.forName(name, true, Reflect.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            try {
                return Class.forName(name, true, Thread.currentThread().getContextClassLoader());
            } catch (ClassNotFoundException e2) {
                throw new IllegalStateException("class " + name + " not found", e2);
            }
        }
    }

    private static Method find(Class<?> c, String name, Object[] args) {
        for (Method m : c.getMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
            Class<?>[] p = m.getParameterTypes();
            boolean ok = true;
            for (int i = 0; i < p.length && ok; i++) ok = args[i] == null ? !p[i].isPrimitive() : box(p[i]).isInstance(args[i]);
            if (ok) {
                m.setAccessible(true);
                return m;
            }
        }
        throw new IllegalStateException("no method " + c.getSimpleName() + "." + name + " for " + args.length + " args");
    }

    private static Class<?> box(Class<?> p) {
        if (!p.isPrimitive()) return p;
        if (p == long.class) return Long.class;
        if (p == int.class) return Integer.class;
        if (p == boolean.class) return Boolean.class;
        if (p == double.class) return Double.class;
        if (p == float.class) return Float.class;
        if (p == short.class) return Short.class;
        if (p == byte.class) return Byte.class;
        return Character.class;
    }
}

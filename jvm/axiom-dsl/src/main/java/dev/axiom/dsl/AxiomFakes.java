package dev.axiom.dsl;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Zero-ByteBuddy, zero-MockK lightweight interface fake builder.
 *
 * <p>Unlike MockK/Mockito (which generate subclasses at runtime via ByteBuddy, bloating Metaspace
 * and breaking Project Leyden AOT profiles), {@code AxiomFakes} uses standard JDK interface proxies
 * with explicit stubbing and call recording—keeping setup sub-millisecond and RTS-transparent.
 */
public final class AxiomFakes {

    private AxiomFakes() {}

    public record Invocation(String methodName, List<Object> args) {}

    public static final class FakeBuilder<T> {
        private final Class<T> iface;
        private final Map<String, Function<Object[], Object>> handlers = new ConcurrentHashMap<>();
        private final List<Invocation> recorded = Collections.synchronizedList(new ArrayList<>());

        FakeBuilder(Class<T> iface) {
            if (!iface.isInterface()) {
                throw new IllegalArgumentException("AxiomFakes requires an interface (no ByteBuddy subclassing): " + iface.getName());
            }
            this.iface = iface;
        }

        public FakeBuilder<T> on(String methodName, Function<Object[], Object> handler) {
            handlers.put(methodName, handler);
            return this;
        }

        public FakeBuilder<T> returning(String methodName, Object constantResult) {
            handlers.put(methodName, args -> constantResult);
            return this;
        }

        public List<Invocation> invocations() {
            return Collections.unmodifiableList(recorded);
        }

        @SuppressWarnings("unchecked")
        public T build() {
            return (T) Proxy.newProxyInstance(
                    iface.getClassLoader(),
                    new Class<?>[] {iface},
                    (proxy, method, args) -> {
                        if ("toString".equals(method.getName()) && method.getParameterCount() == 0) {
                            return "AxiomFake<" + iface.getSimpleName() + ">";
                        }
                        if ("hashCode".equals(method.getName()) && method.getParameterCount() == 0) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(method.getName()) && method.getParameterCount() == 1) {
                            return proxy == args[0];
                        }
                        Object[] safeArgs = args == null ? new Object[0] : args;
                        recorded.add(new Invocation(method.getName(), List.of(safeArgs)));
                        Function<Object[], Object> fn = handlers.get(method.getName());
                        if (fn != null) {
                            return fn.apply(safeArgs);
                        }
                        return defaultReturn(method.getReturnType());
                    });
        }

        private static Object defaultReturn(Class<?> rt) {
            if (rt == void.class || rt == Void.class) return null;
            if (rt == boolean.class) return false;
            if (rt == int.class) return 0;
            if (rt == long.class) return 0L;
            if (rt == double.class) return 0.0;
            if (rt == float.class) return 0.0f;
            if (rt == short.class) return (short) 0;
            if (rt == byte.class) return (byte) 0;
            if (rt == char.class) return '\0';
            return null;
        }
    }

    public static <T> FakeBuilder<T> fake(Class<T> iface) {
        return new FakeBuilder<>(iface);
    }
}

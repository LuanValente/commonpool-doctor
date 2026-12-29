package dev.commonpooldoctor.agent;

import dev.commonpooldoctor.bootstrap.TraceSnapshot;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Supplier;

/**
 * Captura na borda do request (M0: MDC via reflexão/MethodHandles em org.slf4j.MDC).
 *
 * <p>Os MethodHandles do provedor são resolvidos aqui, fora do hook (premain/agentmain).
 * No hot path o supplier só invoca handles já resolvidos. Se o provedor não existe,
 * o supplier devolve null (o bridge converte em EMPTY).</p>
 */
final class BoundaryCapture {
    private static final String MDC_CLASS = "org.slf4j.MDC";
    private static final String MDC_RESOURCE = "org/slf4j/MDC.class";

    private BoundaryCapture() {
    }

    static Supplier<Object> create(Config cfg) {
        MethodHandle get = resolveMdcGet();
        if (get == null) {
            return () -> null;
        }
        final String[] requestIdKeys = cfg.mdcKeys("requestId");
        final String[] traceIdKeys = cfg.mdcKeys("traceId");
        final String[] spanIdKeys = cfg.mdcKeys("spanId");
        final String[] endpointKeys = cfg.mdcKeys("endpoint");

        return () -> {
            try {
                String requestId = firstNonNull(get, requestIdKeys);
                String traceId = firstNonNull(get, traceIdKeys);
                String spanId = firstNonNull(get, spanIdKeys);
                String endpoint = firstNonNull(get, endpointKeys);
                if (requestId == null && traceId == null && spanId == null && endpoint == null) {
                    return null;
                }
                return new TraceSnapshot(requestId, traceId, spanId, endpoint, null);
            } catch (Throwable t) {
                return null;
            }
        };
    }

    private static MethodHandle resolveMdcGet() {
        try {
            ClassLoader app = ClassLoader.getSystemClassLoader();
            // Evita ClassNotFoundException (e log em -Xlog:exceptions) quando não há SLF4J.
            if (app.getResource(MDC_RESOURCE) == null) {
                return null;
            }
            Class<?> mdc = Class.forName(MDC_CLASS, false, app);
            return MethodHandles.publicLookup()
                    .findStatic(mdc, "get", MethodType.methodType(String.class, String.class));
        } catch (Throwable t) {
            return null;
        }
    }

    private static String firstNonNull(MethodHandle get, String[] keys) throws Throwable {
        for (String key : keys) {
            if (key == null || key.isEmpty()) {
                continue;
            }
            Object value = get.invoke(key);
            if (value instanceof String s && !s.isEmpty()) {
                return s;
            }
        }
        return null;
    }
}

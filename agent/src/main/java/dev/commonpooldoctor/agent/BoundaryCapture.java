package dev.commonpooldoctor.agent;

import dev.commonpooldoctor.bootstrap.TraceSnapshot;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Supplier;

/**
 * Captura na borda do request.
 *
 * <p>Ordem por campo (primeiro não-vazio vence): MDC via {@code org.slf4j.MDC}
 * (MethodHandles resolvidos fora do hook) -> system properties
 * {@code commonpool.doctor.capture.<campo>} (fallback sem SLF4J; campo do
 * snapshot, não do MDC). Sem nada -> {@code null} (o Bridge converte em
 * {@code EMPTY}). Nada de OTel no M1.</p>
 */
final class BoundaryCapture {
    private static final String MDC_CLASS = "org.slf4j.MDC";
    private static final String MDC_RESOURCE = "org/slf4j/MDC.class";
    private static final String SYS_PREFIX = "commonpool.doctor.capture.";

    private BoundaryCapture() {
    }

    static Supplier<Object> create(Config cfg) {
        MethodHandle get = resolveMdcGet();
        final String[] requestIdKeys = cfg.mdcKeys("requestId");
        final String[] traceIdKeys = cfg.mdcKeys("traceId");
        final String[] spanIdKeys = cfg.mdcKeys("spanId");
        final String[] endpointKeys = cfg.mdcKeys("endpoint");

        return () -> {
            try {
                String requestId = firstNonNull(get, requestIdKeys);
                if (requestId == null) {
                    requestId = sys(SYS_PREFIX + "requestId");
                }
                String traceId = firstNonNull(get, traceIdKeys);
                if (traceId == null) {
                    traceId = sys(SYS_PREFIX + "traceId");
                }
                String spanId = firstNonNull(get, spanIdKeys);
                if (spanId == null) {
                    spanId = sys(SYS_PREFIX + "spanId");
                }
                String endpoint = firstNonNull(get, endpointKeys);
                if (endpoint == null) {
                    endpoint = sys(SYS_PREFIX + "endpoint");
                }
                if (requestId == null && traceId == null && spanId == null && endpoint == null) {
                    return null;
                }
                return new TraceSnapshot(requestId, traceId, spanId, endpoint, null);
            } catch (Throwable t) {
                return null;
            }
        };
    }

    private static String sys(String name) {
        try {
            String v = System.getProperty(name);
            return (v == null || v.isEmpty()) ? null : v;
        } catch (Throwable t) {
            return null;
        }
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
        if (get == null) {
            return null;
        }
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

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
 * snapshot, não do MDC). OTel (doc 05 §6) só quando {@code propagate} inclui
 * {@code otel}: traceId/spanId de {@code Span.current()}, endpoint dos
 * atributos configurados e {@code Context.current()} no campo opaco.
 * Sem nada -> {@code null} (o Bridge converte em {@code EMPTY}).</p>
 */
final class BoundaryCapture {
    private static final String MDC_CLASS = "org.slf4j.MDC";
    private static final String MDC_RESOURCE = "org/slf4j/MDC.class";
    private static final String SYS_PREFIX = "commonpool.doctor.capture.";

    private BoundaryCapture() {
    }

    static Supplier<Object> create(Config cfg) {
        // Resolução lazy: em Spring Boot fat jar o app carrega SLF4J/OTel no
        // LaunchedClassLoader (TCCL do request), invisível no premain (system loader).
        final LazyMdc lazyMdc = new LazyMdc();
        boolean wantOtel = "otel".equals(cfg.propagate()) || "all".equals(cfg.propagate());
        final LazyOtel lazyOtel = wantOtel ? new LazyOtel(cfg) : null;
        final String[] requestIdKeys = cfg.mdcKeys("requestId");
        final String[] traceIdKeys = cfg.mdcKeys("traceId");
        final String[] spanIdKeys = cfg.mdcKeys("spanId");
        final String[] endpointKeys = cfg.mdcKeys("endpoint");

        return () -> {
            try {
                MethodHandle get = lazyMdc.handle();
                OtelHandles otel = lazyOtel != null ? lazyOtel.handle() : null;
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
                Object otelContext = null;
                if (otel != null) {
                    try {
                        if (traceId == null) traceId = otel.traceId();
                        if (spanId == null) spanId = otel.spanId();
                        if (endpoint == null) endpoint = otel.endpoint();
                        if (requestId == null) requestId = traceId;
                        otelContext = otel.context();
                    } catch (Throwable ignored) {
                        otelContext = null;
                    }
                }
                if (requestId == null && traceId == null && spanId == null && endpoint == null && otelContext == null) {
                    return null;
                }
                return new TraceSnapshot(requestId, traceId, spanId, endpoint, otelContext);
            } catch (Throwable t) {
                return null;
            }
        };
    }

    /** Resolve o MDC na primeira captura (thread de request, TCCL do app) e cacheia. */
    private static final class LazyMdc {
        private volatile MethodHandle handle;

        MethodHandle handle() {
            MethodHandle h = handle;
            if (h != null) {
                return h;
            }
            synchronized (this) {
                if (handle == null) {
                    handle = resolveMdcGet();
                }
                return handle;
            }
        }
    }

    /** Resolve os handles OTel na primeira captura e cacheia. */
    private static final class LazyOtel {
        private final Config cfg;
        private volatile OtelHandles handles;

        LazyOtel(Config cfg) {
            this.cfg = cfg;
        }

        OtelHandles handle() {
            OtelHandles h = handles;
            if (h != null) {
                return h;
            }
            synchronized (this) {
                if (handles == null) {
                    handles = OtelHandles.resolve(cfg);
                }
                return handles;
            }
        }
    }

    /** Handles OTel resolvidos uma vez (fora do hook); tudo via reflexão no app loader. */
    static final class OtelHandles {
        private final MethodHandle contextCurrent;
        private final MethodHandle spanCurrent;
        private final MethodHandle spanContext;
        private final MethodHandle getTraceId;
        private final MethodHandle getSpanId;
        private final MethodHandle isValid;
        private final MethodHandle spanAttribute;
        private final String[] endpointAttrs;

        private OtelHandles(MethodHandle cc, MethodHandle sc, MethodHandle sctx,
                            MethodHandle gt, MethodHandle gs, MethodHandle iv,
                            MethodHandle sa, String[] ea) {
            this.contextCurrent = cc; this.spanCurrent = sc; this.spanContext = sctx;
            this.getTraceId = gt; this.getSpanId = gs; this.isValid = iv;
            this.spanAttribute = sa; this.endpointAttrs = ea;
        }

        static OtelHandles resolve(Config cfg) {
            try {
                ClassLoader app = AppClassResolver.find("io/opentelemetry/context/Context.class");
                if (app == null) {
                    if (cfg.verbose()) {
                        System.err.println("[commonpool-doctor] OTel API nao encontrada no app classloader");
                        System.err.flush();
                    }
                    return null;
                }
                Class<?> ctx = Class.forName("io.opentelemetry.context.Context", false, app);
                Class<?> span = Class.forName("io.opentelemetry.api.trace.Span", false, app);
                Class<?> spanCtx = Class.forName("io.opentelemetry.api.trace.SpanContext", false, app);
                MethodHandles.Lookup lk = MethodHandles.publicLookup();
                MethodHandle cc = lk.findStatic(ctx, "current", MethodType.methodType(ctx));
                MethodHandle sc = lk.findStatic(span, "current", MethodType.methodType(span));
                MethodHandle sctx = lk.findVirtual(span, "getSpanContext", MethodType.methodType(spanCtx));
                MethodHandle gt = lk.findVirtual(spanCtx, "getTraceId", MethodType.methodType(String.class));
                MethodHandle gs = lk.findVirtual(spanCtx, "getSpanId", MethodType.methodType(String.class));
                MethodHandle iv = lk.findVirtual(spanCtx, "isValid", MethodType.methodType(boolean.class));
                // getAttribute(AttributeKey) foi removido na API OTel 1.69+; endpoint por
                // atributo do span e opcional e nao pode derrubar traceId/spanId/context.
                MethodHandle sa = null;
                MethodHandle keyOf = null;
                try {
                    Class<?> key = Class.forName("io.opentelemetry.api.common.AttributeKey", false, app);
                    sa = lk.findVirtual(span, "getAttribute",
                            MethodType.methodType(Object.class, key));
                    keyOf = lk.findStatic(key, "stringKey",
                            MethodType.methodType(key, String.class));
                } catch (Throwable ignored) {
                    sa = null;
                    keyOf = null;
                }
                MethodHandle attr = (sa != null && keyOf != null) ? sa : null;
                OtelHandles h = new OtelHandles(cc, sc, sctx, gt, gs, iv, attr, cfg.otelEndpointAttributes());
                h.keyOf = (attr != null) ? keyOf : null;
                return h;
            } catch (Throwable t) {
                if (cfg.verbose()) {
                    System.err.println("[commonpool-doctor] OTel handles indisponiveis: " + t);
                    System.err.flush();
                }
                return null;
            }
        }

        private MethodHandle keyOf;
        private Class<?> keyClass;

        private Object spanContextOrNull() throws Throwable {
            Object span = spanCurrent.invoke();
            if (span == null) return null;
            return spanContext.invoke(span);
        }

        String traceId() throws Throwable {
            Object sctx = spanContextOrNull();
            if (sctx == null) return null;
            if (!(boolean) isValid.invoke(sctx)) return null;
            Object v = getTraceId.invoke(sctx);
            return v instanceof String s && !s.isEmpty() ? s : null;
        }

        String spanId() throws Throwable {
            Object sctx = spanContextOrNull();
            if (sctx == null) return null;
            if (!(boolean) isValid.invoke(sctx)) return null;
            Object v = getSpanId.invoke(sctx);
            return v instanceof String s && !s.isEmpty() ? s : null;
        }

        String endpoint() throws Throwable {
            Object span = spanCurrent.invoke();
            if (span == null || keyOf == null) return null;
            for (String attr : endpointAttrs) {
                try {
                    Object key = keyOf.invoke(attr);
                    Object v = spanAttribute.invoke(span, key);
                    if (v instanceof String s && !s.isEmpty()) return s;
                } catch (Throwable ignored) {
                    // próximo atributo
                }
            }
            return null;
        }

        Object context() throws Throwable {
            return contextCurrent.invoke();
        }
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
            ClassLoader app = AppClassResolver.find(MDC_RESOURCE);
            // Evita ClassNotFoundException (e log em -Xlog:exceptions) quando não há SLF4J.
            if (app == null) {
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

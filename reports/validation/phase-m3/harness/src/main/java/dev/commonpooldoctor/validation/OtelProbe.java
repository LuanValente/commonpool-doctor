package dev.commonpooldoctor.validation;

import java.lang.reflect.Method;

/** Sonda OTel por reflexao: nao adiciona dependencia OTel ao harness. Nunca lanca. */
final class OtelProbe {
    private OtelProbe() {
    }

    static String currentTraceId() {
        ClassLoader tccl = null;
        try {
            tccl = Thread.currentThread().getContextClassLoader();
        } catch (Throwable ignored) {
        }
        ClassLoader[] loaders = { tccl, OtelProbe.class.getClassLoader(), ClassLoader.getSystemClassLoader(), null };
        for (ClassLoader cl : loaders) {
            try {
                Class<?> span = Class.forName("io.opentelemetry.api.trace.Span", false, cl);
                Class<?> spanCtx = Class.forName("io.opentelemetry.api.trace.SpanContext", false, cl);
                if (spanCtx == null) {
                    continue;
                }
                Object current = span.getMethod("current").invoke(null);
                Object sc = span.getMethod("getSpanContext").invoke(current);
                Method valid = spanCtx.getMethod("isValid");
                if (!(boolean) valid.invoke(sc)) {
                    return null; // API encontrada, sem span ativo
                }
                Object id = spanCtx.getMethod("getTraceId").invoke(sc);
                return id instanceof String s && !s.isEmpty() ? s : null;
            } catch (Throwable t) {
                if (System.getenv("HARNESS_OTEL_DEBUG") != null) {
                    System.err.println("OTEL_PROBE_FAIL loader=" + cl + " " + t);
                }
                // tenta o proximo loader
            }
        }
        return null;
    }
}

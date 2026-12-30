package dev.commonpooldoctor.agent;

import dev.commonpooldoctor.bootstrap.Sentinel;
import dev.commonpooldoctor.bootstrap.TraceSnapshot;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Propagação de contexto para o app (doc 05 §5): aplica MDC e/ou OTel do
 * snapshot na thread do worker durante a tarefa e restaura no fim.
 *
 * <p>MDC: apenas as chaves configuradas ({@code mdc.requestId/traceId/spanId/
 * endpoint} — primeira chave da lista resolvida no apply; nunca copia o mapa
 * inteiro, nunca {@code clear()}). OTel: {@code Context.current().makeCurrent()}
 * via MethodHandle, com {@code Scope.close()} no fim; só quando o snapshot tem
 * {@code otelContext}. Tarefa {@code EMPTY}: com {@code clearOnEmpty=true}
 * remove as 4 chaves do worker (e restaura no fim). Tudo via reflexão no app
 * loader, resolvido na criação; ausência degrada para off com 1 aviso no
 * {@code CpDAgentInfo} (via stderr uma vez).</p>
 */
final class AppContextAttacher implements Function<Object, AutoCloseable> {
    private static final String MDC_CLASS = "org.slf4j.MDC";
    private static final String MDC_RESOURCE = "org/slf4j/MDC.class";
    private static final String CONTEXT_CLASS = "io.opentelemetry.context.Context";
    private static final String SCOPED_VALUE_RESOURCE = "io/opentelemetry/context/Context.class";

    private final boolean mdcEnabled;
    private final boolean otelEnabled;
    private final boolean clearOnEmpty;
    private final String[] requestIdKeys;
    private final String[] traceIdKeys;
    private final String[] spanIdKeys;
    private final String[] endpointKeys;
    private final MethodHandle mdcGet;
    private final MethodHandle mdcPut;
    private final MethodHandle mdcRemove;
    private final MethodHandle contextCurrent;
    private final MethodHandle contextMakeCurrent;
    private final MethodHandle scopeClose;
    private volatile boolean warnedMdc;
    private volatile boolean warnedOtel;

    AppContextAttacher(Config cfg) {
        String mode = cfg.propagate();
        boolean wantMdc = "mdc".equals(mode) || "all".equals(mode);
        boolean wantOtel = "otel".equals(mode) || "all".equals(mode);
        this.clearOnEmpty = cfg.propagateClearOnEmpty();
        this.requestIdKeys = cfg.mdcKeys("requestId");
        this.traceIdKeys = cfg.mdcKeys("traceId");
        this.spanIdKeys = cfg.mdcKeys("spanId");
        this.endpointKeys = cfg.mdcKeys("endpoint");

        MethodHandle get = null, put = null, remove = null;
        if (wantMdc) {
            try {
                ClassLoader app = ClassLoader.getSystemClassLoader();
                if (app.getResource(MDC_RESOURCE) != null) {
                    Class<?> mdc = Class.forName(MDC_CLASS, false, app);
                    MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                    get = lookup.findStatic(mdc, "get", MethodType.methodType(String.class, String.class));
                    put = lookup.findStatic(mdc, "put", MethodType.methodType(void.class, String.class, String.class));
                    remove = lookup.findStatic(mdc, "remove", MethodType.methodType(void.class, String.class));
                }
            } catch (Throwable ignored) {
                get = null; put = null; remove = null;
            }
        }
        this.mdcGet = get; this.mdcPut = put; this.mdcRemove = remove;
        this.mdcEnabled = wantMdc && get != null;

        MethodHandle cc = null, cm = null, sc = null;
        if (wantOtel) {
            try {
                ClassLoader app = ClassLoader.getSystemClassLoader();
                if (app.getResource(SCOPED_VALUE_RESOURCE) != null) {
                    Class<?> ctx = Class.forName(CONTEXT_CLASS, false, app);
                    Class<?> scope = Class.forName("io.opentelemetry.context.Scope", false, app);
                    MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                    cc = lookup.findStatic(ctx, "current", MethodType.methodType(ctx));
                    cm = lookup.findVirtual(ctx, "makeCurrent", MethodType.methodType(scope));
                    sc = lookup.findVirtual(scope, "close", MethodType.methodType(void.class));
                }
            } catch (Throwable ignored) {
                cc = null; cm = null; sc = null;
            }
        }
        this.contextCurrent = cc; this.contextMakeCurrent = cm; this.scopeClose = sc;
        this.otelEnabled = wantOtel && cc != null && cm != null && sc != null;
    }

    boolean mdcAvailable() { return mdcEnabled; }
    boolean otelAvailable() { return otelEnabled; }

    @Override
    public AutoCloseable apply(Object ctxObject) {
        try {
            if (!mdcEnabled && !otelEnabled) {
                warnOnce("propagate degradado para off (provedor ausente)");
                return null;
            }
            boolean isEmpty = ctxObject == Sentinel.EMPTY;
            TraceSnapshot snap = ctxObject instanceof TraceSnapshot s ? s : null;
            if (snap == null && !isEmpty) {
                return null; // null ctx: thread já tem o contexto (invoke na request thread)
            }
            List<Runnable> closers = new ArrayList<>(3);
            if (mdcEnabled) {
                applyMdc(ctxObject, snap, isEmpty, closers);
            }
            if (otelEnabled && snap != null && snap.otelContext() != null) {
                try {
                    Object scope = contextMakeCurrent.invoke(snap.otelContext());
                    if (scope != null) {
                        closers.add(() -> {
                            try { scopeClose.invoke(scope); } catch (Throwable ignored) {}
                        });
                    }
                } catch (Throwable ignored) {
                    // degrada silenciosamente para este apply
                }
            }
            if (closers.isEmpty()) {
                return null;
            }
            return () -> {
                // fecha em ordem inversa (OTel por último aplicado, primeiro fechado)
                for (int i = closers.size() - 1; i >= 0; i--) {
                    try { closers.get(i).run(); } catch (Throwable ignored) {}
                }
            };
        } catch (Throwable t) {
            return null;
        }
    }

    private void applyMdc(Object ctxObject, TraceSnapshot snap, boolean isEmpty, List<Runnable> closers) {
        try {
            if (isEmpty && !clearOnEmpty) {
                return;
            }
            String[] allKeys = concatKeys();
            Map<String, String> prev = new HashMap<>(allKeys.length * 2);
            for (String key : allKeys) {
                try {
                    Object v = mdcGet.invoke(key);
                    prev.put(key, v instanceof String s ? s : null);
                } catch (Throwable ignored) {
                    prev.put(key, null);
                }
            }
            if (isEmpty) {
                for (String key : allKeys) {
                    mdcRemove.invoke(key);
                }
            } else if (snap != null) {
                putFirstNonNull(requestIdKeys, snap.requestId());
                putFirstNonNull(traceIdKeys, snap.traceId());
                putFirstNonNull(spanIdKeys, snap.spanId());
                putFirstNonNull(endpointKeys, snap.endpoint());
            }
            closers.add(() -> {
                for (Map.Entry<String, String> e : prev.entrySet()) {
                    try {
                        if (e.getValue() != null) mdcPut.invoke(e.getKey(), e.getValue());
                        else mdcRemove.invoke(e.getKey());
                    } catch (Throwable ignored) {
                        // nunca propaga
                    }
                }
            });
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private void putFirstNonNull(String[] keys, String value) throws Throwable {
        if (value == null || keys.length == 0) {
            return;
        }
        // aplica na primeira chave configurada do campo
        mdcPut.invoke(keys[0], value);
    }

    private String[] concatKeys() {
        List<String> all = new ArrayList<>(4);
        addFirst(all, requestIdKeys);
        addFirst(all, traceIdKeys);
        addFirst(all, spanIdKeys);
        addFirst(all, endpointKeys);
        return all.toArray(new String[0]);
    }

    private static void addFirst(List<String> list, String[] keys) {
        if (keys.length > 0 && !list.contains(keys[0])) {
            list.add(keys[0]);
        }
    }

    private void warnOnce(String msg) {
        if (!warnedMdc && !warnedOtel) {
            warnedMdc = true;
            warnedOtel = true;
            try {
                System.err.println("[commonpool-doctor] " + msg);
                System.err.flush();
            } catch (Throwable ignored) {
                // nunca propaga
            }
        }
    }
}
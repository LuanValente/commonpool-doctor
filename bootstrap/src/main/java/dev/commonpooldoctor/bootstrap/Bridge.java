package dev.commonpooldoctor.bootstrap;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Ponte de bootstrap. Só usa tipos JDK (Object, String, ThreadLocal, Supplier,
 * Function, AutoCloseable) e é o único tipo que o bytecode instrumentado de
 * ForkJoinTask enxerga.
 *
 * <p>Nenhum método propaga exceção: tudo é protegido por try/catch (Throwable).
 * A guarda GUARD é por thread e cobre a execução do bridge (captura/enter/exit),
 * não o corpo de exec() da tarefa.</p>
 *
 * <p>O {@link TaskListener} (registrado pelo agente) é chamado dentro de
 * {@code enter}/{@code exit} <b>só quando o enter não foi {@code SKIP}</b>:
 * empilha e desempilha sempre juntos (doc 06 §2).</p>
 */
public final class Bridge {
    /** Pilha lógica de execução: qual snapshot está ativo nesta thread agora. */
    private static final ThreadLocal<Object> CURRENT = new ThreadLocal<>();

    /** Guarda de reentrância (classloading/recursão dentro do hook). */
    private static final ThreadLocal<Boolean> GUARD = new ThreadLocal<>();

    /** Token interno: enter() não mexeu em CURRENT; exit() não deve restaurar nada. */
    private static final Object SKIP = new Object();

    /** Capturado sem request. Nunca é aplicado ao MDC/OTel. */
    public static final Object EMPTY = Sentinel.EMPTY;

    private static volatile Supplier<Object> boundaryCapture;
    private static volatile Function<Object, AutoCloseable> appContextAttacher;
    private static volatile TaskListener taskListener;
    private static volatile TaskContextMap contextMap;
    private static volatile boolean installed;

    private Bridge() {
    }

    /**
     * Preenche os ganchos voláteis do bridge. Chamado pelo agente via MethodHandles
     * na inicialização (premain/agentmain), fora do hook.
     */
    public static void init(Supplier<Object> capture, Function<Object, AutoCloseable> attacher) {
        try {
            boundaryCapture = capture;
            appContextAttacher = attacher;
            installed = true;
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    /** Registra o listener de tarefas (agente) e o mapa de contexto do modo MAP. */
    public static void initTaskTracking(TaskListener listener, TaskContextMap map) {
        try {
            taskListener = listener;
            contextMap = map;
            installed = true;
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    public static TaskListener taskListener() {
        try {
            return taskListener;
        } catch (Throwable t) {
            return null;
        }
    }

    public static TaskContextMap contextMap() {
        try {
            return contextMap;
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean isInstalled() {
        try {
            return installed;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Snapshot ativo nesta thread (pode ser null, EMPTY ou TraceSnapshot). */
    public static Object current() {
        try {
            return CURRENT.get();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Contexto para uma tarefa que está sendo enfileirada em fork().
     * Ordem: CURRENT (herança por referência, 0 alocação) -> guarda -> captura na
     * borda -> EMPTY. Nunca lança.
     */
    public static Object currentForFork() {
        try {
            Object cur = CURRENT.get();
            if (cur != null) {
                return cur; // inclui EMPTY
            }
            if (isGuarded()) {
                return null; // reentrância: não captura, não aloca
            }
            GUARD.set(Boolean.TRUE);
            try {
                Supplier<Object> s = boundaryCapture;
                if (s == null) {
                    return EMPTY;
                }
                Object snap = s.get();
                return (snap != null) ? snap : EMPTY;
            } catch (Throwable t) {
                return EMPTY;
            } finally {
                GUARD.set(Boolean.FALSE);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Instala o contexto da tarefa na thread atual e devolve o anterior (token opaco
     * para exit). Salvar antes de aplicar; restaurar no exit.
     *
     * <p>Se a tarefa não tem ctx (ex.: invoke() na thread chamadora), herda o CURRENT
     * atual; sem CURRENT, captura na borda apenas para os filhos/herança, sem tocar
     * em MDC/OTel do app. Retorna SKIP se a guarda estiver ativa — nesse caso o
     * listener <b>não</b> é chamado (nem no enter, nem no exit correspondente).</p>
     */
    public static Object enter(Object task, Object ctxOfTask) {
        try {
            if (isGuarded()) {
                return SKIP;
            }
            GUARD.set(Boolean.TRUE);
            try {
                Object prev = CURRENT.get();
                Object effective = (ctxOfTask != null) ? ctxOfTask : prev;
                if (effective == null) {
                    Supplier<Object> s = boundaryCapture;
                    if (s != null) {
                        try {
                            Object snap = s.get();
                            effective = (snap != null) ? snap : EMPTY;
                        } catch (Throwable t) {
                            effective = EMPTY;
                        }
                    }
                }
                if (effective == null) {
                    CURRENT.remove();
                } else {
                    CURRENT.set(effective);
                }
                TaskListener listener = taskListener;
                if (listener != null) {
                    try {
                        listener.enter(task, effective);
                    } catch (Throwable ignored) {
                        // listener nunca quebra o app
                    }
                }
                return prev;
            } finally {
                GUARD.set(Boolean.FALSE);
            }
        } catch (Throwable t) {
            return SKIP;
        }
    }

    /**
     * Aplica o contexto do app (MDC/OTel) quando a propagação está ligada.
     * No M1 o attacher é null (propagate é M2): devolve null sem tocar em nada.
     */
    public static AutoCloseable applyAppContext(Object ctxOfTask) {
        try {
            Function<Object, AutoCloseable> f = appContextAttacher;
            if (f == null) {
                return null;
            }
            if (isGuarded()) {
                return null;
            }
            GUARD.set(Boolean.TRUE);
            try {
                return f.apply(ctxOfTask);
            } catch (Throwable t) {
                return null;
            } finally {
                GUARD.set(Boolean.FALSE);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Fecha o scope do app (se houver) e restaura exatamente o CURRENT anterior.
     * Chama {@code listener.exit(task)} só quando o enter correspondente não foi
     * SKIP; {@code prev == SKIP} não faz nada (nem listener).
     */
    public static void exit(Object task, Object prev, AutoCloseable scope) {
        try {
            if (prev == SKIP) {
                return;
            }
            TaskListener listener = taskListener;
            if (listener != null) {
                try {
                    listener.exit(task);
                } catch (Throwable ignored) {
                    // nunca propaga
                }
            }
            if (scope != null) {
                try {
                    scope.close();
                } catch (Throwable ignored) {
                    // nunca propaga
                }
            }
            if (prev == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(prev);
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    // ---- modo MAP (doc 08 A): funções do mapa, sempre sob a guarda ----

    /** Publica currentForFork() para a tarefa se ela ainda não tem contexto. */
    public static void mapOnFork(Object task) {
        try {
            TaskContextMap map = contextMap;
            if (map == null || task == null) {
                return;
            }
            if (map.get(task) != null) {
                return;
            }
            Object ctx = currentForFork();
            if (ctx != null) {
                map.putIfAbsent(task, ctx);
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    public static Object mapGet(Object task) {
        try {
            TaskContextMap map = contextMap;
            return (map == null) ? null : map.get(task);
        } catch (Throwable t) {
            return null;
        }
    }

    public static Object mapRemove(Object task) {
        try {
            TaskContextMap map = contextMap;
            return (map == null) ? null : map.remove(task);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Modo efetivo do mapa para o CpDAgentInfo: MAP ou MAP-DEGRADED. */
    public static boolean mapDegraded() {
        try {
            TaskContextMap map = contextMap;
            return map != null && map.isDegraded();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isGuarded() {
        try {
            return Boolean.TRUE.equals(GUARD.get());
        } catch (Throwable t) {
            return false;
        }
    }
}

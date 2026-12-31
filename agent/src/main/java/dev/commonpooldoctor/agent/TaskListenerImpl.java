package dev.commonpooldoctor.agent;

import dev.commonpooldoctor.bootstrap.TaskListener;
import dev.commonpooldoctor.bootstrap.TraceSnapshot;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ForkJoinWorkerThread;

/**
 * Implementação do {@link TaskListener} no agente: pilha de frames LIFO por
 * thread (doc 06 §2), só {@link ForkJoinWorkerThread}, arrays que crescem e
 * nunca encolhem, evento reutilizado por thread.
 *
 * <p>{@code sample}: emite só tarefas com {@code dur >= task.minDuration}
 * (default = {@code block.threshold}); {@code all}: emite tudo;
 * {@code off}: nada. {@code CpDTaskExec.isEnabled()} falso não preenche nada.
 * Nenhum método lança.</p>
 */
final class TaskListenerImpl implements TaskListener {
    private static final int INITIAL_FRAMES = 32;

    private final String mode;
    private final long minDurationNanos;
    private final ForkJoinPool common = ForkJoinPool.commonPool();
    private final ThreadLocal<Frames> frames = new ThreadLocal<>();
    private final ThreadLocal<CpDTaskExec> event = new ThreadLocal<>();

    static final class Frames {
        long[] startMs = new long[INITIAL_FRAMES];
        long[] startNanos = new long[INITIAL_FRAMES];
        Object[] ctx = new Object[INITIAL_FRAMES];
        int depth;
    }

    TaskListenerImpl(Config cfg) {
        this.mode = cfg.taskEventMode();
        this.minDurationNanos = cfg.taskMinDurationMs() * 1_000_000L;
    }

    String mode() {
        return mode;
    }

    @Override
    public void enter(Object task, Object ctx) {
        try {
            if (!"off".equals(mode)) {
                Frames f = frames.get();
                if (f == null) {
                    f = new Frames();
                    frames.set(f);
                }
                if (f.depth == f.ctx.length) {
                    grow(f);
                }
                int i = f.depth;
                f.startMs[i] = System.currentTimeMillis();
                f.startNanos[i] = System.nanoTime();
                f.ctx[i] = ctx;
                f.depth = i + 1;
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    @Override
    public void exit(Object task) {
        try {
            if ("off".equals(mode)) {
                return;
            }
            Frames f = frames.get();
            if (f == null || f.depth == 0) {
                return;
            }
            int i = --f.depth;
            long durNs = System.nanoTime() - f.startNanos[i];
            Object ctx = f.ctx[i];
            f.ctx[i] = null;
            boolean emit = "all".equals(mode) || durNs >= minDurationNanos;
            if (emit) {
                emit(task, ctx, f.startMs[i], durNs);
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private void emit(Object task, Object ctx, long startMs, long durNs) {
        try {
            CpDTaskExec e = event.get();
            if (e == null) {
                e = new CpDTaskExec();
                event.set(e);
            }
            if (!e.isEnabled()) {
                return; // custo zero quando a gravação não quer o evento
            }
            e.taskClass = (task == null) ? "<unknown>" : task.getClass().getName();
            e.poolKind = poolKind(task);
            e.startEpochMillis = startMs;
            e.durationNanos = durNs;
            if (ctx instanceof TraceSnapshot s) {
                e.requestId = s.requestId();
                e.traceId = s.traceId();
                e.spanId = s.spanId();
                e.endpoint = s.endpoint();
            } else {
                e.requestId = null;
                e.traceId = null;
                e.spanId = null;
                e.endpoint = null;
            }
            e.sample = "sample".equals(mode);
            e.commit();
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private int poolKind(Object task) {
        try {
            ForkJoinPool pool = null;
            if (task instanceof ForkJoinTask) {
                pool = ((ForkJoinTask<?>) task).getPool();
            }
            Thread current = Thread.currentThread();
            if (pool == null && current instanceof ForkJoinWorkerThread worker) {
                pool = worker.getPool();
            }
            if (pool == null) {
                // Help-join / invoke direto no caller: ForkJoinTask.getPool() e null
                // nessa execucao, mas a tarefa pertence ao trabalho do commonPool
                // visto pela requisicao; inclui no escopo common (poolKind 0).
                return 0;
            }
            return pool == common ? 0 : 1;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void grow(Frames f) {
        int n = f.ctx.length * 2;
        long[] ms = new long[n];
        long[] ns = new long[n];
        Object[] ctx = new Object[n];
        System.arraycopy(f.startMs, 0, ms, 0, f.depth);
        System.arraycopy(f.startNanos, 0, ns, 0, f.depth);
        System.arraycopy(f.ctx, 0, ctx, 0, f.depth);
        f.startMs = ms;
        f.startNanos = ns;
        f.ctx = ctx;
    }
}

package dev.commonpooldoctor.junit;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingStream;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Listener em memória do modo teste (doc 10 M2): consome os eventos de
 * bloqueio do JDK e, se o agente estiver ativo, os {@code CpDTaskExec} via
 * {@link RecordingStream}; faz o join temporal no fim do teste (mesma regra
 * do CLI, doc 06 §3) e devolve o pior bloqueio em worker do commonPool.
 *
 * <p>Sem agente, casa por nome da thread worker. Nada de arquivo: o stream
 * é aberto no início do teste e fechado no fim.</p>
 */
final class BlockingListener implements AutoCloseable {
    static final String TASK_EVENT = "dev.commonpooldoctor.CpDTaskExec";
    static final Set<String> BLOCK_EVENTS = Set.of(
            "jdk.ThreadPark", "jdk.JavaMonitorEnter", "jdk.JavaMonitorWait", "jdk.ThreadSleep",
            "jdk.SocketRead", "jdk.SocketWrite", "jdk.FileRead", "jdk.FileWrite");
    static final String WORKER_PREFIX = "ForkJoinPool.commonPool-worker-";

    private final RecordingStream stream;
    private final List<Task> tasks = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Block> blocks = new ConcurrentLinkedQueue<>();

    BlockingListener(long thresholdMs) {
        stream = new RecordingStream();
        for (String name : BLOCK_EVENTS) {
            try {
                stream.enable(name).withThreshold(Duration.ofMillis(thresholdMs)).withStackTrace();
            } catch (Throwable ignored) {
                // evento ausente nesta JDK: o join reaplica o threshold
            }
        }
        try {
            stream.enable(TASK_EVENT);
        } catch (Throwable ignored) {
            // agente ausente: join por nome da thread
        }
        stream.onEvent(e -> {
            try {
                if (BLOCK_EVENTS.contains(e.getEventType().getName())) {
                    onBlock(e);
                } else if (TASK_EVENT.equals(e.getEventType().getName())) {
                    onTask(e);
                }
            } catch (Throwable ignored) {
                // listener nunca derruba o teste
            }
        });
        stream.startAsync();
    }

    private void onTask(RecordedEvent e) {
        Task t = new Task();
        t.threadName = str(e, "threadName");
        t.startEpochMillis = lng(e, "startEpochMillis");
        t.durationNanos = lng(e, "durationNanos");
        t.requestId = str(e, "requestId");
        t.endpoint = str(e, "endpoint");
        t.startEpochMs = e.getStartTime().toEpochMilli();
        tasks.add(t);
    }

    private void onBlock(RecordedEvent e) {
        Block b = new Block();
        try {
            b.threadName = e.getThread() == null ? null : e.getThread().getJavaName();
        } catch (Throwable ignored) {
            b.threadName = null;
        }
        if (b.threadName == null) {
            b.threadName = str(e, "threadName");
        }
        b.eventType = e.getEventType().getName();
        try {
            b.durationMs = e.getDuration().toMillis();
        } catch (Throwable ignored) {
            b.durationMs = 0L;
        }
        b.startEpochMs = e.getStartTime().toEpochMilli();
        b.stack = stackSummary(e);
        if (b.threadName != null && b.threadName.startsWith(WORKER_PREFIX)) {
            blocks.add(b);
        }
    }

    /** Pior bloqueio (>= minBlockedMs) em worker, com request/endpoint do join quando houver tarefa. */
    Block worst(long minBlockedMs) {
        Block best = null;
        for (Block b : blocks) {
            if (b.durationMs < minBlockedMs) {
                continue;
            }
            Task joined = joinTask(b);
            if (joined != null) {
                b.requestId = joined.requestId;
                b.endpoint = joined.endpoint;
            }
            if (best == null || b.durationMs > best.durationMs) {
                best = b;
            }
        }
        return best;
    }

    private Task joinTask(Block b) {
        Task best = null;
        long bestSlack = Long.MAX_VALUE;
        for (Task t : tasks) {
            if (!b.threadName.equals(t.threadName)) {
                continue;
            }
            long endMs = t.startEpochMillis + t.durationNanos / 1_000_000L;
            // tolerância de 5 ms (mesmo desvio documentado do CLI/join M1)
            boolean covers = b.startEpochMs >= t.startEpochMillis - 5L
                    && b.startEpochMs <= endMs + 5L;
            if (!covers) {
                continue;
            }
            long slack = Math.abs(b.startEpochMs - t.startEpochMillis)
                    + Math.abs(b.startEpochMs - endMs);
            if (slack < bestSlack) {
                bestSlack = slack;
                best = t;
            }
        }
        return best;
    }

    @Override
    public void close() {
        try {
            stream.close();
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private static String str(RecordedEvent e, String field) {
        try {
            return e.getString(field);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long lng(RecordedEvent e, String field) {
        try {
            return e.getLong(field);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static String stackSummary(RecordedEvent e) {
        try {
            if (e.getStackTrace() == null) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            List<String> frames = new ArrayList<>();
            for (var f : e.getStackTrace().getFrames()) {
                String type = f.getType();
                String method = f.getMethod() == null ? "?" : f.getMethod().getName();
                frames.add(type + "." + method + "(" + f.getLineNumber() + ")");
                if (frames.size() >= 8) {
                    break;
                }
            }
            return String.join("\n", frames);
        } catch (Throwable ignored) {
            return "";
        }
    }

    static final class Task {
        String threadName;
        long startEpochMillis;
        long durationNanos;
        long startEpochMs;
        String requestId;
        String endpoint;
    }

    static final class Block {
        String threadName;
        String eventType;
        long durationMs;
        long startEpochMs;
        String stack;
        String requestId;
        String endpoint;
    }
}
package dev.commonpooldoctor.cli;

import dev.commonpooldoctor.CpDAgentInfoEvent;
import dev.commonpooldoctor.CpDTaskExecEvent;
import dev.commonpooldoctor.CpDTaskStartEvent;
import jdk.jfr.Recording;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ForkJoinPool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D-33/D-34: janela da gravacao vs janela de tarefas, escopo/descarte (non-worker,
 * idle-worker, pool-out-of-scope) e identidade de inScopeBlockEvents.
 */
final class ReportClassificationTest {

    private static void infoEvent() {
        CpDAgentInfoEvent info = new CpDAgentInfoEvent();
        info.blockThresholdMs = 10L;
        info.taskMinDurationMs = 10L;
        info.poolScope = "common";
        info.parallelism = 7;
        info.poolSize = 7;
        info.commit();
    }

    private static CpDTaskExecEvent taskEvent(String cls, Runnable body) {
        long startMs = System.currentTimeMillis();
        long startNs = System.nanoTime();
        body.run();
        long durNs = System.nanoTime() - startNs;
        CpDTaskExecEvent ev = new CpDTaskExecEvent();
        ev.taskClass = cls;
        ev.poolKind = 0;
        ev.startEpochMillis = startMs;
        ev.durationNanos = durNs;
        ev.sample = false;
        return ev;
    }

    /** Executa a tarefa e comita o CpDTaskExec na MESMA thread do worker. */
    private static void runTask(String threadName, String cls, boolean withContext, Runnable body) throws Exception {
        runOn(threadName, () -> {
            long startMs = System.currentTimeMillis();
            long startNs = System.nanoTime();
            body.run();
            long durNs = System.nanoTime() - startNs;
            CpDTaskExecEvent ev = new CpDTaskExecEvent();
            ev.taskClass = cls;
            ev.poolKind = 0;
            ev.startEpochMillis = startMs;
            ev.durationNanos = durNs;
            if (withContext) {
                ev.requestId = "req-1";
                ev.traceId = "trace-1";
                ev.spanId = "span-1";
                ev.endpoint = "GET /ctx";
            }
            ev.sample = false;
            ev.commit();
        });
    }

    private static void runOn(String threadName, Runnable body) throws Exception {
        Thread t = new Thread(body, threadName);
        t.start();
        t.join();
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void recordingWindowSeparateFromTaskWindow(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("window.jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.start();
            CpDTaskExecEvent ev = taskEvent("demo.ShortTask", () -> sleepQuiet(12));
            ev.commit();
            sleepQuiet(300);
            r.stop();
        }
        Report.Result res = Report.analyze(List.of(out), new Report.Options());
        assertEquals(0, res.exitCode);
        Report.Analysis a = res.analysis;
        long taskDuration = a.tasks.get(0).endMs - a.tasks.get(0).startMs;
        assertTrue(taskDuration < 100, "janela de tarefas deve ser curta: " + taskDuration);
        long recDuration = a.recordingEndMs - a.recordingStartMs;
        assertTrue(recDuration >= 300, "janela de gravacao deve refletir a duracao real: " + recDuration);

        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"recordingWindow\": {\"startMs\": " + a.recordingStartMs + ", \"endMs\": " + a.recordingEndMs + "}"), j);
        assertTrue(j.contains("\"taskWindow\": {\"startMs\": " + a.tasks.get(0).startMs), j);
        assertTrue(j.contains("\"window\": {\"start\": \""), j);

        StringBuilder text = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString()}, text, new StringBuilder()));
        assertTrue(text.toString().contains("janela da gravacao: "), text.toString());
        assertTrue(text.toString().contains("janela de tarefas: "), text.toString());
    }

    @Test
    void nonWorkerThreadOnlyInDiscardNeverUnattributed(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("non-worker.jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.enable(CpDAgentInfoEvent.class).withoutThreshold();
            r.start();
            infoEvent();
            runOn("http-nio-8080-exec-1", () -> sleepQuiet(80));
            r.stop();
        }
        Report.Options opts = new Report.Options();
        opts.minBlockedMs = 25;
        Report.Result res = Report.analyze(List.of(out), opts);
        assertEquals(0, res.exitCode);
        Report.Analysis a = res.analysis;
        assertEquals(0L, a.unattributed.size(), "non-worker nunca entra em unattributed");
        assertEquals(0L, a.unattributedNanos);
        assertEquals(0L, a.inScopeEvents);
        assertEquals(0L, a.attributedEvents + a.taskEvents);
        assertEquals(1L, a.discarded.get("non-worker-thread"));
        assertEquals(1L, a.discardedNanos.get("non-worker-thread") > 0 ? 1L : 0L);
        assertEquals(1L, a.discarded.get("non-worker-thread") + a.discarded.get("pool-out-of-scope")
                + a.discarded.get("idle-worker"), "so o descarte de non-worker");

        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString(), "--min-blocked-ms", "25", "--format", "json"},
                json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"nonWorkerThread\": 1"), j);
        assertTrue(j.contains("\"unattributedEvents\": 0"), j);
        assertTrue(j.contains("\"inScopeBlockEvents\": 0"), j);
        assertFalse(j.contains("http-nio-8080-exec-1"), j);
    }

    @Test
    void idleCommonWorkerGoesToIdleWorkerBucket(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("idle.jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadPark").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.enable(CpDAgentInfoEvent.class).withoutThreshold();
            r.start();
            infoEvent();
            ForkJoinPool pool = ForkJoinPool.commonPool();
            pool.submit(() -> { }).get();
            sleepQuiet(150);
            // acorda o worker ocioso para o JFR gravar o ThreadPark de awaitWork
            pool.submit(() -> { }).get();
            sleepQuiet(50);
            r.stop();
        }
        Report.Options opts = new Report.Options();
        opts.minBlockedMs = 1;
        Report.Result res = Report.analyze(List.of(out), opts);
        assertEquals(0, res.exitCode);
        Report.Analysis a = res.analysis;
        // Outras threads do JVM (main, cleaner etc.) tambem param e caem em non-worker-thread;
        // o que importa e que o worker ocioso do commonPool vai para idle-worker e nao para
        // unattributed nem para non-worker-thread.
        assertTrue(a.discarded.get("idle-worker") >= 1L,
                "esperava idle-worker >= 1, veio " + a.discarded);
        assertTrue(a.unattributed.isEmpty(), "worker ocioso nao e unattributed");
        assertEquals(0L, a.discarded.get("outside-task"), "idle nao conta como outside-task");
        assertEquals(0L, a.attributedEvents + a.taskEvents);
        long inScopeDiscard = a.discarded.get("below-threshold") + a.discarded.get("idle-worker")
                + a.discarded.get("outside-task") + a.discarded.get("no-snapshot")
                + a.discarded.get("endpoint-filtered");
        assertEquals(inScopeDiscard, a.inScopeEvents, "identidade de eventos com idle-worker");
    }

    @Test
    void customForkJoinPoolWorkerIsPoolOutOfScope(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("custom-pool.jfr");
        ForkJoinPool custom = new ForkJoinPool(1);
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.enable(CpDAgentInfoEvent.class).withoutThreshold();
            r.start();
            infoEvent();
            custom.submit(() -> sleepQuiet(80)).get();
            r.stop();
        } finally {
            custom.shutdownNow();
        }
        Report.Options opts = new Report.Options();
        opts.minBlockedMs = 25;
        Report.Result res = Report.analyze(List.of(out), opts);
        assertEquals(0, res.exitCode);
        Report.Analysis a = res.analysis;
        assertEquals(0L, a.discarded.get("non-worker-thread"), "worker de FJP customizado nao e non-worker");
        assertEquals(1L, a.discarded.get("pool-out-of-scope"));
        assertTrue(a.unattributed.isEmpty());
        assertEquals(0L, a.inScopeEvents);

        assertFalse(Report.isCommonWorkerName("ForkJoinPool-1-worker-1"));
        assertTrue(Report.isForkJoinWorkerName("ForkJoinPool-1-worker-1"));
        assertTrue(Report.isCommonWorkerName("ForkJoinPool.commonPool-worker-7"));
        assertTrue(Report.isForkJoinWorkerName("ForkJoinPool.commonPool-worker-7"));
        assertFalse(Report.isCommonWorkerName("http-nio-8080-exec-1"));
        assertFalse(Report.isForkJoinWorkerName("http-nio-8080-exec-1"));

        Report.Options all = new Report.Options();
        all.minBlockedMs = 25;
        all.poolScope = "all";
        Report.Analysis scopedAll = Report.analyze(List.of(out), all).analysis;
        assertEquals(0L, scopedAll.discarded.get("pool-out-of-scope"));
        assertEquals(1L, scopedAll.unattributed.size(), "com poolScope=all o worker customizado entra no escopo");
        assertEquals(1L, scopedAll.inScopeEvents);
    }

    @Test
    void inScopeIdentityHoldsForEventsAndMillis(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("identity.jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.start();
            // atribuido nivel 1 (worker com tarefa e contexto)
            runTask("ForkJoinPool.commonPool-worker-1", "demo.Ctx", true, () -> sleepQuiet(60));
            // tarefa sem contexto (nivel 2)
            runTask("ForkJoinPool.commonPool-worker-2", "demo.NoCtx", false, () -> sleepQuiet(60));
            // worker no escopo sem tarefa (unattributed/outside-task)
            runOn("ForkJoinPool.commonPool-worker-3", () -> sleepQuiet(60));
            // abaixo do limite (margem folgada: no Windows sleep(5) ~15 ms, bem abaixo de 40)
            runOn("ForkJoinPool.commonPool-worker-4", () -> sleepQuiet(5));
            // non-worker (fora do escopo)
            runOn("http-nio-8080-exec-1", () -> sleepQuiet(60));
            r.stop();
        }
        Report.Options opts = new Report.Options();
        opts.minBlockedMs = 40;
        Report.Result res = Report.analyze(List.of(out), opts);
        assertEquals(0, res.exitCode);
        Report.Analysis a = res.analysis;
        assertEquals(1L, a.attributedEvents);
        assertEquals(1L, a.taskEvents);
        assertEquals(1L, a.unattributed.size());
        assertEquals(1L, a.discarded.get("below-threshold"));
        assertEquals(1L, a.discarded.get("non-worker-thread"));
        long inScopeDiscardEvents = a.discarded.get("below-threshold") + a.discarded.get("idle-worker")
                + a.discarded.get("outside-task") + a.discarded.get("no-snapshot") + a.discarded.get("endpoint-filtered");
        assertEquals(a.inScopeEvents, a.attributedEvents + a.taskEvents + inScopeDiscardEvents,
                "identidade de eventos: inScope = atribuidos + descartes de escopo");
        long inScopeDiscardNanos = a.discardedNanos.get("below-threshold") + a.discardedNanos.get("idle-worker")
                + a.discardedNanos.get("outside-task") + a.discardedNanos.get("no-snapshot")
                + a.discardedNanos.get("endpoint-filtered");
        assertEquals(a.inScopeNanos, a.attributedNanos + a.taskNanos + inScopeDiscardNanos,
                "identidade de ms: inScope = atribuidos + descartes de escopo");
        assertEquals(a.unattributed.size(), a.discarded.get("outside-task"),
                "unattributedEvents == discarded.outsideTask (nao somar ambos)");
        assertEquals(0L, a.discarded.get("no-snapshot"), "tarefa sem snapshot vira nivel 2; noSnapshot fica reservado 0");
        long expectedTotal = a.attributedEvents + a.taskEvents + a.agentInternalEvents + a.unattributed.size();

        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString(), "--min-blocked-ms", "40", "--format", "json"},
                json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"totalBlockEvents\": " + expectedTotal), j);
        assertTrue(j.contains("\"blockEvents\": " + (a.attributedEvents + a.taskEvents)),
                "blockedEvents do gate = nivel 1 + nivel 2: " + j);
        assertTrue(j.contains("\"noContextEvents\": " + a.taskEvents), j);
        assertTrue(j.contains("\"inScopeBlockEvents\": " + a.inScopeEvents), j);
        assertTrue(j.contains("\"inScopeBlockedMs\": " + (a.inScopeNanos / 1_000_000L)), j);
        assertTrue(j.contains("\"unattributedEvents\": " + a.unattributed.size()), j);
    }

    private static void infoSampleEvent() {
        CpDAgentInfoEvent info = new CpDAgentInfoEvent();
        info.blockThresholdMs = 10L;
        info.taskMinDurationMs = 10L;
        info.taskEventMode = "sample";
        info.poolScope = "common";
        info.parallelism = 7;
        info.poolSize = 7;
        info.commit();
    }

    @Test
    void samplingWarningSuppressedWhenTaskStartPresent(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("task-start.jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDTaskStartEvent.class).withoutThreshold();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.enable(CpDAgentInfoEvent.class).withoutThreshold();
            r.start();
            infoSampleEvent();
            runOn("ForkJoinPool.commonPool-worker-1", () -> {
                long startMs = System.currentTimeMillis();
                long startNs = System.nanoTime();
                CpDTaskStartEvent s = new CpDTaskStartEvent();
                s.taskClass = "demo.Task";
                s.poolKind = 0;
                s.startEpochMillis = startMs;
                s.commit();
                sleepQuiet(40);
                CpDTaskExecEvent ev = new CpDTaskExecEvent();
                ev.taskClass = "demo.Task";
                ev.poolKind = 0;
                ev.startEpochMillis = startMs;
                ev.durationNanos = System.nanoTime() - startNs;
                ev.sample = true;
                ev.commit();
            });
            sleepQuiet(30);
            r.stop();
        }
        StringBuilder text = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString()}, text, new StringBuilder()));
        String t = text.toString();
        assertTrue(t.contains("CpDTaskStart presente"), t);
        assertFalse(t.contains("amostragem de CpDTaskExec pode omitir tarefas"), t);
    }

    @Test
    void samplingWarningShownWithoutTaskStart(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("no-task-start.jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.enable(CpDAgentInfoEvent.class).withoutThreshold();
            r.start();
            infoSampleEvent();
            runOn("ForkJoinPool.commonPool-worker-1", () -> {
                long startMs = System.currentTimeMillis();
                long startNs = System.nanoTime();
                sleepQuiet(40);
                CpDTaskExecEvent ev = new CpDTaskExecEvent();
                ev.taskClass = "demo.Task";
                ev.poolKind = 0;
                ev.startEpochMillis = startMs;
                ev.durationNanos = System.nanoTime() - startNs;
                ev.sample = true;
                ev.commit();
            });
            sleepQuiet(30);
            r.stop();
        }
        StringBuilder text = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString()}, text, new StringBuilder()));
        String t = text.toString();
        assertTrue(t.contains("amostragem de CpDTaskExec pode omitir tarefas < 10 ms"), t);
        assertFalse(t.contains("CpDTaskStart presente"), t);
    }
}

package dev.commonpooldoctor.cli;

import dev.commonpooldoctor.CpDStarvationEvent;
import dev.commonpooldoctor.CpDTaskStartEvent;
import jdk.jfr.Recording;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fase 6: episodio do sampler e candidato; so confirma com eventos de bloqueio
 * JFR sobrepostos de >= parallelism-1 workers distintos (nao ociosos).
 */
final class StarvationConfirmationTest {

    private static Path record(Path dir, int parallelism, int sleepingWorkers) throws Exception {
        Path out = dir.resolve("starv-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDStarvationEvent.class).withoutThreshold();
            r.start();
            long startMs = System.currentTimeMillis();
            Thread[] workers = new Thread[sleepingWorkers];
            for (int i = 0; i < sleepingWorkers; i++) {
                final int id = i + 1;
                workers[i] = new Thread(() -> {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }, "ForkJoinPool.commonPool-worker-" + id);
                workers[i].start();
            }
            Thread.sleep(60);
            CpDStarvationEvent ev = new CpDStarvationEvent();
            ev.startEpochMillis = startMs;
            ev.durationMillis = 400;
            ev.kind = 1;
            ev.peakQueued = 0;
            ev.parallelism = parallelism;
            ev.poolSize = parallelism;
            ev.activeAtPeak = sleepingWorkers;
            ev.runningAtPeak = 0;
            ev.stealDelta = 0;
            ev.partial = false;
            ev.commit();
            for (Thread w : workers) w.join();
            Thread.sleep(30);
            r.stop();
        }
        return out;
    }

    @Test
    void confirmedWhenEnoughWorkersBlocked(@TempDir Path dir) throws Exception {
        Path jfr = record(dir, 3, 2);
        StringBuilder out = new StringBuilder();
        int code = Main.run(new String[] {"report", jfr.toString(), "--format", "json", "--explain"}, out, new StringBuilder());
        assertEquals(0, code);
        String json = out.toString();
        assertTrue(json.contains("\"starvationConfirmed\": 1"), json);
        assertTrue(json.contains("\"starvationCandidates\": 0"), json);
        assertTrue(json.contains("\"confirmed\": true"), json);
        assertTrue(json.contains("\"blockedWorkers\": 2"), json);
        assertTrue(json.contains("\"requiredBlockedWorkers\": 2"), json);
        assertTrue(json.contains("\"blockedRatio\": 0.6667"), json);
        assertTrue(json.contains("\"confirmationSource\": \"jfr-overlap\""), json);

        StringBuilder text = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--explain"}, text, new StringBuilder()));
        assertTrue(text.toString().contains("confirmado"), text.toString());
        assertTrue(text.toString().contains("confirmados 1"), text.toString());
        assertTrue(text.toString().contains("starvation: episodio do sampler e candidato"), text.toString());

        StringBuilder gate = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString()}, gate, new StringBuilder());
        assertEquals(1, gateCode, gate.toString());
        assertTrue(gate.toString().contains("workers 2/2 (fonte jfr-overlap, sem request context)"), gate.toString());
    }

    /**
     * Fase 1: sampler com amostras sustentadas + CpDTaskStart parcial + bloco sintetico
     * (sleep em andamento sem evento JFR) + gate padrao starvationConfirmed=0.
     */
    private static Path recordSampler(Path dir) throws Exception {
        Path out = dir.resolve("sampler-" + System.nanoTime() + ".jfr");
        long startMs;
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDTaskStartEvent.class).withoutThreshold();
            r.enable(CpDStarvationEvent.class).withoutThreshold();
            r.start();
            startMs = System.currentTimeMillis();
            final long taskStart = startMs;
            Thread worker = new Thread(() -> {
                CpDTaskStartEvent s = new CpDTaskStartEvent();
                s.taskClass = "demo.SleepTask";
                s.poolKind = 0;
                s.startEpochMillis = taskStart;
                s.commit();
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }, "ForkJoinPool.commonPool-worker-1");
            worker.start();
            Thread.sleep(60);
            CpDStarvationEvent ev = new CpDStarvationEvent();
            ev.startEpochMillis = startMs;
            ev.durationMillis = 400;
            ev.kind = 0;
            ev.peakQueued = 3;
            ev.parallelism = 3;
            ev.poolSize = 3;
            ev.activeAtPeak = 1;
            ev.runningAtPeak = 0;
            ev.stealDelta = 0;
            ev.partial = false;
            ev.samples = 10;
            ev.blockedSamples = 9;
            ev.blockedThreadCount = 2;
            ev.requiredBlockedWorkers = 2;
            ev.blockedStacks = "ForkJoinPool.commonPool-worker-1|java.lang.Thread.sleep:-2 <- demo.SleepTask.run:10";
            ev.commit();
            worker.join();
            Thread.sleep(30);
            r.stop();
        }
        return out;
    }

    @Test
    void samplerConfirmsWithSustainedSamplesAndSynthesizesBlock(@TempDir Path dir) throws Exception {
        Path jfr = recordSampler(dir);
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 1"), j);
        assertTrue(j.contains("\"partialTasks\": 1"), j);
        assertTrue(j.contains("\"noRequestContextEvents\": 1"), j);
        assertTrue(j.contains("\"noRequestContextBlockedMs\":"), j);
        assertTrue(j.contains("\"requestContext\": \"none\""), j);
        assertTrue(j.contains("\"samples\": 10"), j);
        assertTrue(j.contains("\"blockedSamples\": 9"), j);
        assertTrue(j.contains("\"blockedThreadCount\": 2"), j);
        assertTrue(j.contains("\"blockedWorkers\": 0"), j);
        assertTrue(j.contains("\"blockedRatio\": 0.6667"), j);
        assertTrue(j.contains("\"confirmationSource\": \"sampler\""), j);
        assertTrue(j.contains("\"blockedStacks\": [\"ForkJoinPool.commonPool-worker-1|"), j);
        assertTrue(j.contains("\"confidence\": \"task\""), j);
        assertTrue(j.contains("\"endpoint\": \"<sem-contexto>\""), j);

        StringBuilder text = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString()}, text, new StringBuilder()));
        String t = text.toString();
        assertTrue(t.contains("fonte=sampler"), t);
        assertTrue(t.contains("workersBloqueados=2/2 (razao 0.67)"), t);
        assertTrue(t.contains("sem-contexto-de-request"), t);
        assertTrue(t.contains("Tarefas parciais (em andamento)"), t);
        assertTrue(t.contains("parcial(is) CpDTaskStart"), t);

        // Gate padrao (sem --allow-starvation) falha com duracao e workers.
        StringBuilder gate = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString()}, gate, new StringBuilder());
        assertEquals(1, gateCode, gate.toString());
        assertTrue(gate.toString().contains("FAIL  starvationConfirmed: 1 (limite 0) ["), gate.toString());
        assertTrue(gate.toString().contains("BLOCKED_ALL 400 ms, workers 2/2 (fonte sampler, sem request context)"), gate.toString());
        assertTrue(gate.toString().contains("gate: FAIL"), gate.toString());

        // --format json: relatorio JSON na saida (stdout/-o), linhas do gate em stderr, exit 1.
        StringBuilder gateJson = new StringBuilder();
        StringBuilder gateJsonErr = new StringBuilder();
        int gateJsonCode = Main.run(new String[] {"gate", jfr.toString(), "--format", "json"}, gateJson, gateJsonErr);
        assertEquals(1, gateJsonCode, gateJson.toString());
        assertTrue(gateJson.toString().startsWith("{"), gateJson.toString());
        assertTrue(gateJson.toString().contains("\"schemaVersion\": \"1\""), gateJson.toString());
        assertTrue(gateJson.toString().contains("\"starvationConfirmed\": 1"), gateJson.toString());
        assertFalse(gateJson.toString().contains("gate: FAIL"), gateJson.toString());
        assertTrue(gateJsonErr.toString().contains("FAIL  starvationConfirmed: 1 (limite 0)"), gateJsonErr.toString());
        assertTrue(gateJsonErr.toString().contains("gate: FAIL"), gateJsonErr.toString());
        Path jsonFile = dir.resolve("gate-report.json");
        StringBuilder gateFileErr = new StringBuilder();
        int gateFileCode = Main.run(new String[] {"gate", jfr.toString(), "--format", "json", "-o", jsonFile.toString()},
                new StringBuilder(), gateFileErr);
        assertEquals(1, gateFileCode);
        assertTrue(Files.readString(jsonFile).startsWith("{"), Files.readString(jsonFile));
        assertTrue(gateFileErr.toString().contains("gate: FAIL"), gateFileErr.toString());

        // Opt-out: --allow-starvation volta ao comportamento antigo (imprime o relatorio, exit 0).
        StringBuilder allowed = new StringBuilder();
        int allowedCode = Main.run(new String[] {"gate", jfr.toString(), "--allow-starvation"}, allowed, new StringBuilder());
        assertEquals(0, allowedCode, allowed.toString());
        assertTrue(allowed.toString().contains("commonpool-doctor report"), allowed.toString());

        // Regra explicita starvationConfirmed substitui a padrao.
        StringBuilder explicit = new StringBuilder();
        int explicitCode = Main.run(new String[] {"gate", jfr.toString(), "--fail-over", "starvationConfirmed=5"},
                explicit, new StringBuilder());
        assertEquals(0, explicitCode, explicit.toString());
        assertTrue(explicit.toString().contains("PASS  starvationConfirmed: 1 (limite 5)"), explicit.toString());
        assertTrue(explicit.toString().contains("gate: PASS"), explicit.toString());
    }

    /** Bloqueio real em monitor: deve contar como evidencia e impedir sintetico do sampler. */
    private static void realMonitorBlock(Object lock) {
        synchronized (lock) {
            try {
                lock.wait(250);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static Path recordSamplerWithRealMonitorWait(Path dir) throws Exception {
        Path out = dir.resolve("sampler-real-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDTaskStartEvent.class).withoutThreshold();
            r.enable("jdk.JavaMonitorWait").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDStarvationEvent.class).withoutThreshold();
            r.start();
            long startMs = System.currentTimeMillis();
            final long taskStart = startMs;
            final Object lock = new Object();
            Thread worker = new Thread(() -> {
                CpDTaskStartEvent s = new CpDTaskStartEvent();
                s.taskClass = "demo.WaitTask";
                s.poolKind = 0;
                s.startEpochMillis = taskStart;
                s.commit();
                realMonitorBlock(lock);
            }, "ForkJoinPool.commonPool-worker-1");
            worker.start();
            Thread.sleep(60);
            CpDStarvationEvent ev = new CpDStarvationEvent();
            ev.startEpochMillis = startMs;
            ev.durationMillis = 400;
            ev.kind = 0;
            ev.parallelism = 3;
            ev.poolSize = 3;
            ev.activeAtPeak = 1;
            ev.runningAtPeak = 0;
            ev.samples = 10;
            ev.blockedSamples = 9;
            ev.blockedThreadCount = 2;
            ev.requiredBlockedWorkers = 2;
            ev.blockedStacks = "ForkJoinPool.commonPool-worker-1|java.lang.Thread.sleep:-2 <- demo.SleepTask.run:10";
            ev.commit();
            worker.join();
            Thread.sleep(30);
            r.stop();
        }
        return out;
    }

    @Test
    void candidateWithBlockedStacksDoesNotSynthesizeBlock(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("sampler-cand-stacks-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDTaskStartEvent.class).withoutThreshold();
            r.enable(CpDStarvationEvent.class).withoutThreshold();
            r.start();
            long startMs = System.currentTimeMillis();
            final long taskStart = startMs;
            Thread worker = new Thread(() -> {
                CpDTaskStartEvent s = new CpDTaskStartEvent();
                s.taskClass = "demo.SleepTask";
                s.poolKind = 0;
                s.startEpochMillis = taskStart;
                s.commit();
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }, "ForkJoinPool.commonPool-worker-1");
            worker.start();
            Thread.sleep(60);
            CpDStarvationEvent ev = new CpDStarvationEvent();
            ev.startEpochMillis = startMs;
            ev.durationMillis = 400;
            ev.kind = 1;
            ev.parallelism = 3;
            ev.poolSize = 3;
            ev.samples = 10;
            ev.blockedSamples = 7; // 70% < 80% -> candidato
            ev.blockedThreadCount = 2;
            ev.requiredBlockedWorkers = 2;
            ev.blockedStacks = "ForkJoinPool.commonPool-worker-1|java.lang.Thread.sleep:-2 <- demo.SleepTask.run:10";
            ev.commit();
            worker.join();
            Thread.sleep(30);
            r.stop();
        }
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 0"), j);
        assertTrue(j.contains("\"starvationCandidates\": 1"), j);
        assertTrue(j.contains("\"confirmationSource\": \"none\""), j);
        assertTrue(j.contains("\"noRequestContextEvents\": 0"), j);
        assertFalse(j.contains("\"confidence\": \"task\""), j);
        assertFalse(j.contains("\"signature\": \"demo.SleepTask.run"), j);
    }

    @Test
    void realBlockOnWorkerPreventsSyntheticBlock(@TempDir Path dir) throws Exception {
        Path jfr = recordSamplerWithRealMonitorWait(dir);
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 1"), j);
        assertTrue(j.contains("\"confirmationSource\": \"sampler\""), j);
        assertTrue(j.contains("\"blockedWorkers\": 1"), j);
        assertTrue(j.contains("\"blockedThreadCount\": 2"), j);
        assertTrue(j.contains("realMonitorBlock"), j);
        assertFalse(j.contains("\"signature\": \"demo.SleepTask.run"), j);
        assertTrue(j.contains("\"events\": 1"), j);
    }

    @Test
    void samplerSamplesRuleDoesNotConfirmWithoutSustainedSamples(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("sampler-cand-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDStarvationEvent.class).withoutThreshold();
            r.start();
            long startMs = System.currentTimeMillis();
            CpDStarvationEvent ev = new CpDStarvationEvent();
            ev.startEpochMillis = startMs;
            ev.durationMillis = 300;
            ev.kind = 1;
            ev.parallelism = 3;
            ev.poolSize = 3;
            ev.samples = 10;
            ev.blockedSamples = 7; // 70% < 80%
            ev.blockedThreadCount = 2;
            ev.requiredBlockedWorkers = 2;
            ev.blockedStacks = "";
            ev.commit();
            Thread.sleep(30);
            r.stop();
        }
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 0"), j);
        assertTrue(j.contains("\"confirmationSource\": \"none\""), j);
    }

    @Test
    void mergeEpisodesMergesPromotedKindAtSameStart() {
        Report.StarvationEpisode partial = new Report.StarvationEpisode();
        partial.startMs = 1_000L;
        partial.durationMs = 100L;
        partial.kind = 1;
        partial.samples = 5;
        partial.blockedSamples = 4;
        partial.blockedThreadCount = 2;
        partial.blockedStacks = "ForkJoinPool.commonPool-worker-1|a";
        Report.StarvationEpisode full = new Report.StarvationEpisode();
        full.startMs = 1_000L;
        full.durationMs = 400L;
        full.kind = 0;
        full.samples = 10;
        full.blockedSamples = 9;
        full.blockedThreadCount = 2;
        full.blockedStacks = "ForkJoinPool.commonPool-worker-2|b";
        List<Report.StarvationEpisode> merged = Report.mergeEpisodes(List.of(partial, full));
        assertEquals(1, merged.size());
        Report.StarvationEpisode ep = merged.get(0);
        assertEquals(0, ep.kind);
        assertEquals(400L, ep.durationMs);
        assertEquals(10, ep.samples);
        assertEquals(9, ep.blockedSamples);
        assertEquals(2, ep.blockedThreadCount);
        assertTrue(ep.blockedStacks.contains("worker-1"));
        assertTrue(ep.blockedStacks.contains("worker-2"));
    }

    @Test
    void calibratedThresholdUsesTwoThirdsRule() {
        assertEquals(0, Report.requiredBlockedWorkers(1));
        assertEquals(1, Report.requiredBlockedWorkers(2));
        assertEquals(2, Report.requiredBlockedWorkers(3));
        assertEquals(3, Report.requiredBlockedWorkers(4));
        assertEquals(4, Report.requiredBlockedWorkers(5));
        assertEquals(4, Report.requiredBlockedWorkers(6));
        assertEquals(5, Report.requiredBlockedWorkers(7));
        assertEquals(1_431_655_765, Report.requiredBlockedWorkers(Integer.MAX_VALUE));
    }

    @Test
    void malformedCountersNeverConfirmAndAreNormalized(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("malformed-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDStarvationEvent.class).withoutThreshold();
            r.start();
            CpDStarvationEvent ev = new CpDStarvationEvent();
            ev.startEpochMillis = System.currentTimeMillis();
            ev.durationMillis = 300;
            ev.kind = 0;
            ev.parallelism = 3;
            ev.poolSize = 3;
            ev.samples = 10;
            ev.blockedSamples = 20; // impossivel: > samples
            ev.blockedThreadCount = 2;
            ev.requiredBlockedWorkers = 2;
            ev.commit();
            Thread.sleep(30);
            r.stop();
        }
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 0"), j);
        assertTrue(j.contains("\"starvationCandidates\": 1"), j);
        assertTrue(j.contains("\"confirmed\": false"), j);
        assertTrue(j.contains("\"confirmationSource\": \"none\""), j);
        assertTrue(j.contains("\"blockedSamples\": 10"), j);
        assertTrue(j.contains("\"blockedWorkers\": 0"), j);
        assertFalse(j.contains("\"blockedSamples\": 20"), j);
    }

    @Test
    void malformedPartialPoisonsMergedEpisode(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("malformed-merge-" + System.nanoTime() + ".jfr");
        long start;
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDStarvationEvent.class).withoutThreshold();
            r.start();
            start = System.currentTimeMillis();
            CpDStarvationEvent good = new CpDStarvationEvent();
            good.startEpochMillis = start;
            good.durationMillis = 300;
            good.kind = 0;
            good.parallelism = 3;
            good.poolSize = 3;
            good.samples = 10;
            good.blockedSamples = 9;
            good.blockedThreadCount = 2;
            good.requiredBlockedWorkers = 2;
            good.commit();
            CpDStarvationEvent bad = new CpDStarvationEvent();
            bad.startEpochMillis = start;
            bad.durationMillis = 400;
            bad.kind = 0;
            bad.parallelism = 3;
            bad.poolSize = 3;
            bad.samples = 10;
            bad.blockedSamples = -1;
            bad.blockedThreadCount = -1;
            bad.requiredBlockedWorkers = 2;
            bad.commit();
            Thread.sleep(30);
            r.stop();
        }
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", out.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationEpisodes\": 1"), j);
        assertTrue(j.contains("\"starvationConfirmed\": 0"), j);
        assertTrue(j.contains("\"confirmationSource\": \"none\""), j);
        assertTrue(j.contains("\"durationMs\": 400"), j);
        assertTrue(j.contains("\"blockedSamples\": 9"), j);
        assertFalse(j.contains("\"blockedSamples\": -1"), j);
    }

    @Test
    void samplerThresholdBoundaryIsEightyPercent() {
        assertTrue(Report.samplerSustained(4, 5));
        assertTrue(Report.samplerSustained(400, 500));
        assertTrue(Report.samplerSustained(8, 10));
        assertTrue(Report.samplerSustained(281, 281));
        assertFalse(Report.samplerSustained(399, 500));
        assertFalse(Report.samplerSustained(79, 100));
        assertFalse(Report.samplerSustained(7, 10));
        // Forma do run1 (200/281 = 71,2%): abaixo do limiar; 281/281 e limite superior
        // hipotetico (se todas as ~81 amostras nao bloqueadas fossem I/O nativo), nao medicao.
        assertFalse(Report.samplerSustained(200, 281));
        assertFalse(Report.samplerSustained(0, 0));
        assertFalse(Report.samplerSustained(-1, 10));
        assertFalse(Report.samplerSustained(10, -1));
        // Funcao pura: mais amostras bloqueadas do que amostras nunca confirma.
        assertFalse(Report.samplerSustained(6, 5));
        assertFalse(Report.samplerSustained(1, 0));
    }

    @Test
    void parseSigFrameAcceptsNegativeNativeLine() {
        // "java.lang.Thread.sleep:-2": metodo sleep, linha -2 (nativo), sem ":-2" no nome do metodo.
        Report.TopFrame f = Report.parseSigFrame("java.lang.Thread.sleep:-2");
        assertEquals("java.lang.Thread", f.className);
        assertEquals("sleep", f.method);
        assertEquals(-2, f.line);
    }

    @Test
    void confirmsSixWorkersWithFourBlocked(@TempDir Path dir) throws Exception {
        Path jfr = record(dir, 6, 4);
        StringBuilder out = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--format", "json"}, out, new StringBuilder()));
        String json = out.toString();
        assertTrue(json.contains("\"starvationConfirmed\": 1"), json);
        assertTrue(json.contains("\"blockedWorkers\": 4"), json);
        assertTrue(json.contains("\"requiredBlockedWorkers\": 4"), json);
        assertTrue(json.contains("\"blockedRatio\": 0.6667"), json);
    }

    @Test
    void candidateWhenTooFewWorkersBlocked(@TempDir Path dir) throws Exception {
        Path jfr = record(dir, 3, 1);
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 0"), j);
        assertTrue(j.contains("\"starvationCandidates\": 1"), j);
        assertTrue(j.contains("\"confirmed\": false"), j);
        assertTrue(j.contains("\"blockedWorkers\": 1"), j);

        StringBuilder text = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString()}, text, new StringBuilder()));
        assertTrue(text.toString().contains("candidato (nao confirmado)"), text.toString());
        assertTrue(text.toString().contains("candidatos 1"), text.toString());
    }

    /** Episodio com samples 70% (sampler nao confirma) e 3 workers dormindo (simultaneos ou em sequencia). */
    private static Path recordSamplerLowRatio(Path dir, boolean simultaneous, long sleepMs) throws Exception {
        Path out = dir.resolve("sampler-jfr-sim-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDStarvationEvent.class).withoutThreshold();
            r.start();
            long startMs = System.currentTimeMillis();
            Runnable sleep = () -> {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };
            if (simultaneous) {
                Thread[] workers = new Thread[3];
                for (int i = 0; i < workers.length; i++) {
                    workers[i] = new Thread(sleep, "ForkJoinPool.commonPool-worker-" + (i + 1));
                    workers[i].start();
                }
                for (Thread w : workers) {
                    w.join();
                }
            } else {
                for (int i = 0; i < 3; i++) {
                    Thread w = new Thread(sleep, "ForkJoinPool.commonPool-worker-" + (i + 1));
                    w.start();
                    w.join();
                }
            }
            CpDStarvationEvent ev = new CpDStarvationEvent();
            ev.startEpochMillis = startMs;
            ev.durationMillis = 1000;
            ev.kind = 1;
            ev.parallelism = 4;
            ev.poolSize = 4;
            ev.activeAtPeak = 3;
            ev.samples = 10;
            ev.blockedSamples = 7; // 70% < 80% -> sampler nao confirma
            ev.blockedThreadCount = 3;
            ev.requiredBlockedWorkers = 3;
            ev.blockedStacks = "";
            ev.commit();
            Thread.sleep(30);
            r.stop();
        }
        return out;
    }

    @Test
    void jfrSimultaneousConfirmsWhenSamplerRatioFails(@TempDir Path dir) throws Exception {
        Path jfr = recordSamplerLowRatio(dir, true, 700);
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--format", "json", "--explain"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 1"), j);
        assertTrue(j.contains("\"confirmationSource\": \"jfr-simultaneous\""), j);
        assertTrue(j.contains("\"blockedWorkers\": 3"), j);
        assertTrue(j.contains("\"jfrSimultaneousWorkers\": 3"), j);

        StringBuilder gate = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString()}, gate, new StringBuilder());
        assertEquals(1, gateCode);
        assertTrue(gate.toString().contains("FAIL  starvationConfirmed: 1"), gate.toString());
        assertTrue(gate.toString().contains("fonte jfr-simultaneous"), gate.toString());
    }

    @Test
    void jfrShortSimultaneousOverlapDoesNotConfirm(@TempDir Path dir) throws Exception {
        Path jfr = recordSamplerLowRatio(dir, true, 120);
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 0"), j);
        assertTrue(j.contains("\"confirmationSource\": \"none\""), j);
        assertTrue(j.contains("\"confirmed\": false"), j);
        assertTrue(j.contains("\"blockedWorkers\": 3"), j);
        assertTrue(j.contains("\"jfrSimultaneousWorkers\": 3"), j);
    }

    @Test
    void jfrDistinctButNotSimultaneousWorkersDoNotConfirm(@TempDir Path dir) throws Exception {
        Path jfr = recordSamplerLowRatio(dir, false, 120);
        StringBuilder json = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--format", "json"}, json, new StringBuilder()));
        String j = json.toString();
        assertTrue(j.contains("\"starvationConfirmed\": 0"), j);
        assertTrue(j.contains("\"confirmationSource\": \"none\""), j);
        assertTrue(j.contains("\"blockedWorkers\": 3"), j);
        assertTrue(j.contains("\"jfrSimultaneousWorkers\": 1"), j);
        assertTrue(j.contains("\"jfrSimultaneousMs\": 0"), j);
    }
}

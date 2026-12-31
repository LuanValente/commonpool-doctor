package dev.commonpooldoctor.cli;

import dev.commonpooldoctor.CpDStarvationEvent;
import jdk.jfr.Recording;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

        StringBuilder text = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--explain"}, text, new StringBuilder()));
        assertTrue(text.toString().contains("confirmado"), text.toString());
        assertTrue(text.toString().contains("confirmados 1"), text.toString());
        assertTrue(text.toString().contains("starvation: episodio do sampler e candidato"), text.toString());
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
}

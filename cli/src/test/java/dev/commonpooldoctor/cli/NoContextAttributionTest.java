package dev.commonpooldoctor.cli;

import dev.commonpooldoctor.CpDAgentInfoEvent;
import dev.commonpooldoctor.CpDTaskExecEvent;
import dev.commonpooldoctor.bootstrap.Bridge;
import jdk.jfr.Recording;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Atribuicao em camadas: nivel 1 contexto, nivel 2 tarefa+stack, nivel 3 temporal.
 * Dumps sinteticos gerados on-the-fly com CpDTaskExec (evento JFR de teste com o
 * mesmo nome do agente) e jdk.ThreadSleep.
 */
final class NoContextAttributionTest {

    private static final String WORKER = "ForkJoinPool.commonPool-worker-1";

    private static Path recordDump(Path dir, boolean withContext, boolean withSleep) throws Exception {
        Path out = dir.resolve("dump-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.start();
            Thread worker = new Thread(() -> {
                long startMs = System.currentTimeMillis();
                long startNs = System.nanoTime();
                if (withSleep) {
                    fakeRemoteCall();
                } else {
                    busyWork();
                }
                long durNs = System.nanoTime() - startNs;
                CpDTaskExecEvent ev = new CpDTaskExecEvent();
                ev.taskClass = "demo.BrokenApp$$Lambda";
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
            }, WORKER);
            worker.start();
            worker.join();
            r.stop();
        }
        return out;
    }

    private static Path recordAgentInternalDump(Path dir) throws Exception {
        Path out = dir.resolve("agent-internal-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.start();
            Thread worker = Bridge.startWorkerWithEmit();
            worker.join();
            r.stop();
        }
        return out;
    }

    private static Path recordIdleAgentDump(Path dir) throws Exception {
        Path out = dir.resolve("agent-idle-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.start();
            Thread worker = Bridge.startWorkerWithIdle();
            worker.join();
            r.stop();
        }
        return out;
    }

    private static Path recordTaskModeOffDump(Path dir) throws Exception {
        Path out = dir.resolve("event-mode-off-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDAgentInfoEvent.class).withoutThreshold();
            r.start();
            CpDAgentInfoEvent info = new CpDAgentInfoEvent();
            info.taskEventMode = "off";
            info.blockThresholdMs = 10L;
            info.taskMinDurationMs = 10L;
            info.poolScope = "common";
            info.parallelism = 4;
            info.poolSize = 4;
            info.commit();
            Thread worker = new Thread(() -> {
                try {
                    Thread.sleep(80L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, WORKER);
            worker.start();
            worker.join();
            r.stop();
        }
        return out;
    }

    private static Path recordToolThenAppDump(Path dir) throws Exception {
        Path out = dir.resolve("tool-then-app-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.start();
            Thread worker = new Thread(() -> {
                long startMs = System.currentTimeMillis();
                long startNs = System.nanoTime();
                callThroughAgent();
                long durNs = System.nanoTime() - startNs;
                CpDTaskExecEvent ev = new CpDTaskExecEvent();
                ev.taskClass = "demo.App$$Lambda";
                ev.poolKind = 0;
                ev.startEpochMillis = startMs;
                ev.durationNanos = durNs;
                ev.sample = false;
                ev.commit();
            }, WORKER);
            worker.start();
            worker.join();
            r.stop();
        }
        return out;
    }

    /** App (help-join) -> emissao do agente -> sleep: contencao dentro do agente. */
    private static void callThroughAgent() {
        Bridge.exit();
    }

    private static Path recordTwoCallSitesDump(Path dir) throws Exception {
        Path out = dir.resolve("two-sites-" + System.nanoTime() + ".jfr");
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO).withStackTrace();
            r.enable(CpDTaskExecEvent.class).withoutThreshold();
            r.start();
            runTask("ForkJoinPool.commonPool-worker-2", NoContextAttributionTest::callerOne);
            runTask("ForkJoinPool.commonPool-worker-3", NoContextAttributionTest::callerTwo);
            r.stop();
        }
        return out;
    }

    private static void runTask(String name, Runnable body) throws Exception {
        Thread worker = new Thread(() -> {
            long startMs = System.currentTimeMillis();
            long startNs = System.nanoTime();
            body.run();
            long durNs = System.nanoTime() - startNs;
            CpDTaskExecEvent ev = new CpDTaskExecEvent();
            ev.taskClass = "demo.NoCtx$$Lambda";
            ev.poolKind = 0;
            ev.startEpochMillis = startMs;
            ev.durationNanos = durNs;
            ev.sample = false;
            ev.commit();
        }, name);
        worker.start();
        worker.join();
    }

    private static void callerOne() {
        fakeRemoteCall();
    }

    private static void callerTwo() {
        fakeRemoteCall();
    }

    private static void fakeRemoteCall() {
        try {
            Thread.sleep(80L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long busySink;

    private static void busyWork() {
        long s = 0;
        for (int i = 0; i < 100_000; i++) {
            s += i;
        }
        busySink = s;
    }

    private static Report.Analysis analyze(Path jfr) throws Exception {
        Report.Options opts = new Report.Options();
        opts.minBlockedMs = 25L;
        Report.Result r = Report.analyze(List.of(jfr), opts);
        assertEquals(0, r.exitCode);
        return r.analysis;
    }

    @Test
    void noContextTaskIsLevelTwoSemContexto(@TempDir Path dir) throws Exception {
        Path jfr = recordDump(dir, false, true);
        Report.Analysis a = analyze(jfr);

        // Nivel 2: tarefa casada, snapshot vazio.
        assertEquals(0L, a.attributedEvents, "sem contexto: nada no nivel 1");
        assertEquals(1L, a.taskEvents, "um evento de bloqueio nivel 2");
        assertTrue(a.taskNanos >= 80_000_000L);
        assertTrue(a.requests.isEmpty(), "nivel 2 nao cria request");
        assertNotNull(a.endpoints.get(Report.NO_CONTEXT_ENDPOINT));
        assertEquals(1L, a.endpoints.get(Report.NO_CONTEXT_ENDPOINT).events);

        Report.EndpointAgg agg = a.endpoints.get(Report.NO_CONTEXT_ENDPOINT);
        assertEquals(Report.CONFIDENCE_TASK, agg.confidence);
        assertEquals(WORKER, agg.taskThread);
        assertTrue(agg.taskStartEpochMs > 0L);
        assertNotNull(agg.topFrame);
        assertEquals("fakeRemoteCall", agg.topFrame.method);
        assertTrue(agg.topFrame.file.endsWith(".java"));
        assertTrue(agg.perRequestNanos.isEmpty());
        assertTrue(a.unattributed.isEmpty(), "nao vai para unattributed");

        StringBuilder out = new StringBuilder();
        int code = Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25"}, out, new StringBuilder());
        assertEquals(0, code);
        String text = out.toString();
        assertTrue(text.contains("<sem-contexto>"));
        assertTrue(text.contains("  Thread.sleep em "), text);
        assertTrue(text.contains("fakeRemoteCall ("), text);
        assertTrue(text.contains("primitivo: "), text);
        assertTrue(text.contains(", chamado por "), text);
        assertTrue(text.contains("tarefa: " + WORKER + ", "));
        assertEquals(1, agg.stacks.size());
        Report.StackAgg only = agg.stacks.values().iterator().next();
        assertTrue(only.signature.contains("fakeRemoteCall ("), only.signature);
        assertNotNull(only.primitiveFrame);
        // JDK 17/21 registram o frame real do sleep (java.lang.Thread.afterSleep/sleep);
        // no JDK 25 o JFR nao grava frames de Thread.sleep na stack do ThreadSleep, entao o
        // primitivo passa a ser o proprio frame de aplicacao do topo (comportamento do JDK).
        boolean jdkSleepFrame = only.primitiveFrame.startsWith("java.lang.Thread.");
        assertTrue(jdkSleepFrame
                || only.primitiveFrame.startsWith(only.topFrame.className + "." + only.topFrame.method + "("),
                only.primitiveFrame);
        assertFalse(only.primitiveFrame.contains("commonpooldoctor.agent"), only.primitiveFrame);
        assertNotNull(only.callerFrame);
        assertTrue(only.callerFrame.method.contains("recordDump"), only.callerFrame.method);
        assertTrue(text.contains("Eventos com contexto .................. 0"));
        assertTrue(text.contains("Eventos sem contexto (tarefa+stack) ... 1"));

        // Gate: blockedEvents conta nivel 1 + nivel 2 e explicita "[1 sem contexto]".
        StringBuilder gateOut = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString(), "--min-blocked-ms", "25",
                "--fail-over", "blockedEvents=0"}, gateOut, new StringBuilder());
        assertEquals(1, gateCode, "gate blockedEvents=0 deve falhar com bloqueio sem contexto");
        assertTrue(gateOut.toString().contains("FAIL  blockedEvents: 1 (limite 0) [1 sem contexto]"), gateOut.toString());
        assertTrue(gateOut.toString().contains("gate: FAIL"));

        // requestsAffected so conta nivel 1.
        StringBuilder reqOut = new StringBuilder();
        int reqCode = Main.run(new String[] {"gate", jfr.toString(), "--min-blocked-ms", "25",
                "--fail-over", "requestsAffected=0"}, reqOut, new StringBuilder());
        assertEquals(0, reqCode, reqOut.toString());
        assertTrue(reqOut.toString().contains("PASS  requestsAffected: 0"));

        // JSON: confidence/taskThread/taskStartEpochMs/topFrame/topFrame class/method/file/line.
        StringBuilder jsonOut = new StringBuilder();
        int jsonCode = Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25",
                "--format", "json"}, jsonOut, new StringBuilder());
        assertEquals(0, jsonCode);
        String json = jsonOut.toString();
        assertTrue(json.contains("\"confidence\": \"task\""));
        assertTrue(json.contains("\"taskThread\": \"" + WORKER + "\""));
        assertTrue(json.contains("\"taskStartEpochMs\": "));
        assertTrue(json.contains("\"topFrame\": {\"class\": "));
        assertTrue(json.contains("\"callerFrame\": {\"class\": "));
        assertTrue(json.contains("\"primitiveFrame\": \""));
        assertTrue(json.contains("\"method\": \"fakeRemoteCall\""));
        assertTrue(json.contains("\"noContextEvents\": 1"));
        assertTrue(json.contains("\"confidence\": \"none\""));
    }

    @Test
    void contextTaskStaysLevelOne(@TempDir Path dir) throws Exception {
        Path jfr = recordDump(dir, true, true);
        Report.Analysis a = analyze(jfr);

        assertEquals(1L, a.attributedEvents, "com contexto: nivel 1");
        assertEquals(0L, a.taskEvents);
        assertFalse(a.endpoints.containsKey(Report.NO_CONTEXT_ENDPOINT));
        Report.EndpointAgg agg = a.endpoints.get("GET /ctx");
        assertNotNull(agg);
        assertEquals(Report.CONFIDENCE_CONTEXT, agg.confidence);
        assertEquals(1L, agg.events);
        assertEquals(1, agg.perRequestNanos.size());
        assertEquals(1, a.requests.size());
        assertEquals("req-1", a.requests.get("req-1").requestId);

        StringBuilder jsonOut = new StringBuilder();
        int jsonCode = Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25",
                "--format", "json"}, jsonOut, new StringBuilder());
        assertEquals(0, jsonCode);
        assertTrue(jsonOut.toString().contains("\"confidence\": \"context\""));
        assertFalse(jsonOut.toString().contains("\"confidence\": \"task\""));
        assertTrue(jsonOut.toString().contains("\"noContextEvents\": 0"));

        StringBuilder gateOut = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString(), "--min-blocked-ms", "25",
                "--fail-over", "blockedEvents=0"}, gateOut, new StringBuilder());
        assertEquals(1, gateCode);
        assertTrue(gateOut.toString().contains("FAIL  blockedEvents: 1 (limite 0)"));
        assertFalse(gateOut.toString().contains("sem contexto]"));
    }

    @Test
    void agentInternalFramesGoToOwnBucketAndStayOutOfGate(@TempDir Path dir) throws Exception {
        Path jfr = recordAgentInternalDump(dir);
        Report.Analysis a = analyze(jfr);

        assertEquals(0L, a.attributedEvents);
        assertEquals(0L, a.taskEvents, "contencao interna do agente nao e L2 real");
        assertEquals(1L, a.agentInternalEvents);
        assertEquals(0L, a.agentInternalIdleEvents);
        assertEquals(1L, a.agentInternalContentionEvents);
        assertTrue(a.agentInternalNanos >= 80_000_000L);
        assertTrue(a.endpoints.isEmpty());
        assertTrue(a.requests.isEmpty());
        assertTrue(a.unattributed.isEmpty());

        StringBuilder out = new StringBuilder();
        int code = Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25"}, out, new StringBuilder());
        assertEquals(0, code);
        String text = out.toString();
        assertTrue(text.contains("Eventos internos do agente ............ 1 (fora do gate)"), text);
        assertTrue(text.contains("internos ociosos (sleep periodico) .. 0 / 0 ms"), text);
        assertTrue(text.contains("internos contencao real ............. 1 / "), text);
        assertTrue(text.contains("Eventos sem contexto (tarefa+stack) ... 0"), text);
        assertTrue(text.contains("Eventos de bloqueio (>= 25 ms) ........ 0"), text);
        assertFalse(text.contains("<sem-contexto>"), text);

        StringBuilder gateOut = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString(), "--min-blocked-ms", "25",
                "--fail-over", "blockedEvents=0"}, gateOut, new StringBuilder());
        assertEquals(0, gateCode, gateOut.toString());
        assertTrue(gateOut.toString().contains("PASS  blockedEvents: 0 (limite 0)"));
        assertFalse(gateOut.toString().contains("sem contexto]"));

        StringBuilder jsonOut = new StringBuilder();
        int jsonCode = Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25",
                "--format", "json"}, jsonOut, new StringBuilder());
        assertEquals(0, jsonCode);
        String json = jsonOut.toString();
        assertTrue(json.contains("\"agentInternalEvents\": 1"), json);
        assertTrue(json.contains("\"agentInternalBlockedMs\": "));
        assertTrue(json.contains("\"agentInternalIdleEvents\": 0"), json);
        assertTrue(json.contains("\"agentInternalContentionEvents\": 1"), json);
        assertFalse(json.contains("<sem-contexto>"));
    }

    @Test
    void idleAgentSleepIsSeparatedFromContention(@TempDir Path dir) throws Exception {
        Path jfr = recordIdleAgentDump(dir);
        Report.Analysis a = analyze(jfr);
        assertEquals(1L, a.agentInternalEvents);
        assertEquals(1L, a.agentInternalIdleEvents);
        assertEquals(0L, a.agentInternalContentionEvents);
        assertTrue(a.agentInternalIdleNanos >= 80_000_000L);
        assertTrue(a.unattributed.isEmpty());

        StringBuilder jsonOut = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25",
                "--format", "json"}, jsonOut, new StringBuilder()));
        String json = jsonOut.toString();
        assertTrue(json.contains("\"agentInternalIdleEvents\": 1"), json);
        assertTrue(json.contains("\"agentInternalContentionEvents\": 0"), json);
        assertTrue(json.contains("\"agentInternalEvents\": 1"), json);
    }

    @Test
    void gateFailsSafelyWhenTaskEventsAreOffAndBlockingExists(@TempDir Path dir) throws Exception {
        Path jfr = recordTaskModeOffDump(dir);
        Report.Analysis a = analyze(jfr);
        assertEquals(1L, a.unattributed.size());
        assertEquals(0L, a.attributedEvents + a.taskEvents);
        assertTrue(Report.gateDegraded(a));

        StringBuilder gateOut = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString(), "--min-blocked-ms", "25",
                "--fail-over", "blockedEvents=0"}, gateOut, new StringBuilder());
        assertEquals(1, gateCode, gateOut.toString());
        assertTrue(gateOut.toString().contains("FAIL  task.eventMode=off"), gateOut.toString());
        assertTrue(gateOut.toString().contains("gate: FAIL"), gateOut.toString());

        StringBuilder reportOut = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25"},
                reportOut, new StringBuilder()));
        assertTrue(reportOut.toString().contains("task.eventMode=off"), reportOut.toString());
    }

    @Test
    void levelTwoGroupsByBlockingSignatureAndShowsCaller(@TempDir Path dir) throws Exception {
        Path jfr = recordTwoCallSitesDump(dir);
        Report.Analysis a = analyze(jfr);

        assertEquals(0L, a.attributedEvents);
        assertEquals(2L, a.taskEvents);
        assertEquals(0L, a.agentInternalEvents);
        Report.EndpointAgg agg = a.endpoints.get(Report.NO_CONTEXT_ENDPOINT);
        assertNotNull(agg);
        assertEquals(2L, agg.events);
        // Duas tarefas/threads diferentes, mesmo topFrame -> um unico grupo de assinatura.
        assertEquals(1, agg.stacks.size());
        Report.StackAgg stack = agg.stacks.values().iterator().next();
        assertEquals(2L, stack.count);
        assertTrue(stack.signature.startsWith("dev.commonpooldoctor.cli.NoContextAttributionTest.fakeRemoteCall ("), stack.signature);
        assertNotNull(stack.topFrame);
        assertEquals("fakeRemoteCall", stack.topFrame.method);
        assertNotNull(stack.callerFrame);
        assertEquals("callerOne", stack.callerFrame.method);
        assertEquals(Report.CONFIDENCE_TASK, stack.confidence);

        StringBuilder out = new StringBuilder();
        int code = Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25"}, out, new StringBuilder());
        assertEquals(0, code);
        String text = out.toString();
        assertTrue(text.contains("  Thread.sleep em dev.commonpooldoctor.cli.NoContextAttributionTest.fakeRemoteCall ("), text);
        assertTrue(text.contains("    2 eventos, "), text);
        assertTrue(text.contains(", chamado por dev.commonpooldoctor.cli.NoContextAttributionTest.callerOne ("), text);

        StringBuilder gateOut = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString(), "--min-blocked-ms", "25",
                "--fail-over", "blockedEvents=0"}, gateOut, new StringBuilder());
        assertEquals(1, gateCode);
        assertTrue(gateOut.toString().contains("FAIL  blockedEvents: 2 (limite 0) [2 sem contexto]"), gateOut.toString());
    }

    @Test
    void agentContentionOnCallerThreadWithAppFrameBelowIsInternal(@TempDir Path dir) throws Exception {
        // (a) App (help-join) -> Bridge.exit() -> lock/sleep dentro de TaskListenerImpl.emit.
        // O primeiro frame nao-JDK e do agente, mesmo havendo frame de app abaixo
        // (callThroughAgent): e AGENT-INTERNAL (contencao), nunca L1/L2, e o gate passa.
        Path jfr = recordToolThenAppDump(dir);
        Report.Analysis a = analyze(jfr);

        assertEquals(0L, a.attributedEvents, "contencao do agente nao pode virar L1");
        assertEquals(0L, a.taskEvents, "contencao do agente nao pode virar L2");
        assertEquals(1L, a.agentInternalEvents);
        assertEquals(1L, a.agentInternalContentionEvents);
        assertEquals(0L, a.agentInternalIdleEvents);
        assertTrue(a.agentInternalNanos >= 80_000_000L);
        assertTrue(a.endpoints.isEmpty());
        assertTrue(a.requests.isEmpty());

        StringBuilder gateOut = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString(), "--min-blocked-ms", "25",
                "--fail-over", "blockedEvents=0"}, gateOut, new StringBuilder());
        assertEquals(0, gateCode, gateOut.toString());
        assertTrue(gateOut.toString().contains("PASS  blockedEvents: 0 (limite 0)"), gateOut.toString());

        StringBuilder jsonOut = new StringBuilder();
        assertEquals(0, Main.run(new String[] {"report", jfr.toString(), "--min-blocked-ms", "25",
                "--format", "json"}, jsonOut, new StringBuilder()));
        String json = jsonOut.toString();
        assertTrue(json.contains("\"agentInternalContentionEvents\": 1"), json);
        assertTrue(json.contains("\"blockEvents\": 0"), json);
    }

    @Test
    void applicationBlockWithAppFrameOnTopStaysLevelTwo(@TempDir Path dir) throws Exception {
        // (b) Bloqueio da aplicacao chamado de metodo de app: topo e frame de app,
        // sem frames do agente no topo -> continua L2 com topFrame da aplicacao.
        Path jfr = recordDump(dir, false, true);
        Report.Analysis a = analyze(jfr);

        assertEquals(0L, a.agentInternalEvents);
        assertEquals(1L, a.taskEvents);
        assertEquals(0L, a.attributedEvents);
        Report.EndpointAgg agg = a.endpoints.get(Report.NO_CONTEXT_ENDPOINT);
        assertNotNull(agg);
        assertEquals(Report.CONFIDENCE_TASK, agg.confidence);
        assertNotNull(agg.topFrame);
        assertEquals("fakeRemoteCall", agg.topFrame.method);
        assertTrue(agg.topFrame.className.contains("NoContextAttributionTest"));
    }

    @Test
    void noBlockingMeansZeroInAllLevels(@TempDir Path dir) throws Exception {
        Path jfr = recordDump(dir, false, false);
        Report.Options opts = new Report.Options();
        opts.blockThresholdMs = 1000L;
        opts.blockThresholdSet = true;
        Report.Result r = Report.analyze(List.of(jfr), opts);
        assertEquals(0, r.exitCode);
        Report.Analysis a = r.analysis;
        assertEquals(0L, a.attributedEvents);
        assertEquals(0L, a.taskEvents);
        assertEquals(0L, a.agentInternalEvents);
        assertTrue(a.unattributed.isEmpty());
        assertTrue(a.endpoints.isEmpty());
        assertTrue(a.requests.isEmpty());

        StringBuilder gateOut = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", jfr.toString(), "--block-threshold", "1000",
                "--fail-over", "blockedEvents=0"}, gateOut, new StringBuilder());
        assertEquals(0, gateCode, gateOut.toString());
        assertTrue(gateOut.toString().contains("PASS  blockedEvents: 0 (limite 0)"));
    }

    @Test
    void contextFixturesKeepPreviousNumbers() throws Exception {
        // Regressao: fixture com contexto (reports/m2/jdk21-temurin-attach).
        // Antes: 13 atribuidos (7 GET /sleep + 6 GET /cpu). Os 6 de GET /cpu eram espera de
        // monitor dentro de TaskListenerImpl.emit (overhead do agente) e agora vao ao bucket
        // AGENT-INTERNAL; sobram 7 L1 reais e 1 request.
        Path m2 = Path.of("..", "reports", "m2", "jdk21-temurin-attach", "app.jfr");
        if (!Files.isRegularFile(m2)) {
            m2 = Path.of("reports", "m2", "jdk21-temurin-attach", "app.jfr");
        }
        assertTrue(Files.isRegularFile(m2), "fixture reports/m2 ausente");
        Report.Options opts = new Report.Options();
        Report.Result r = Report.analyze(List.of(m2), opts);
        assertEquals(0, r.exitCode);
        Report.Analysis a = r.analysis;
        assertEquals(7L, a.attributedEvents);
        assertEquals(0L, a.taskEvents);
        assertEquals(47L, a.agentInternalEvents);
        assertEquals(1, a.requests.size());
        assertFalse(a.endpoints.containsKey(Report.NO_CONTEXT_ENDPOINT));
        for (Map.Entry<String, Report.EndpointAgg> e : a.endpoints.entrySet()) {
            assertEquals(Report.CONFIDENCE_CONTEXT, e.getValue().confidence, e.getKey());
        }
        StringBuilder gateOut = new StringBuilder();
        int gateCode = Main.run(new String[] {"gate", m2.toString(), "--fail-over", "blockedEvents=0"},
                gateOut, new StringBuilder());
        assertEquals(1, gateCode);
        assertTrue(gateOut.toString().contains("FAIL  blockedEvents: 7 (limite 0)"));
        assertFalse(gateOut.toString().contains("sem contexto]"));

        // Regressao MAP: reports/real-world/stress-map3.jfr = 80 L1 + 318 AGENT-INTERNAL, 16 requests
        // (antes 84 atribuidos: 4 eram emit do agente e saem do gate).
        Path map = Path.of("..", "reports", "real-world", "stress-map3.jfr");
        if (!Files.isRegularFile(map)) {
            map = Path.of("reports", "real-world", "stress-map3.jfr");
        }
        if (Files.isRegularFile(map)) {
            Report.Result mr = Report.analyze(List.of(map), new Report.Options());
            assertEquals(0, mr.exitCode);
            assertEquals(80L, mr.analysis.attributedEvents);
            assertEquals(0L, mr.analysis.taskEvents);
            assertEquals(318L, mr.analysis.agentInternalEvents);
            assertEquals(16, mr.analysis.requests.size());
            assertFalse(mr.analysis.endpoints.containsKey(Report.NO_CONTEXT_ENDPOINT));
        }
    }
}

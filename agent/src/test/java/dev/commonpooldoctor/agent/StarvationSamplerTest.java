package dev.commonpooldoctor.agent;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D-37: evidencia por amostragem inclui I/O nativo em RUNNABLE e o kind usa a evidencia. */
final class StarvationSamplerTest {

    @Test
    void classifiesByEvidenceWithoutUsingRunningCounterAsProof() {
        // Sem evidencia (nem bloqueio parcial) nao ha episodio.
        assertEquals(-1, StarvationSampler.sampleKind(false, false));
        assertEquals(-1, StarvationSampler.sampleKind(false, true));
        // Evidencia suficiente: BLOCKED_ALL mesmo se o contador do pool disser running>0
        // (JDK 25+ devolve running==0 sempre; nao pode ser prova de bloqueio).
        assertEquals(0, StarvationSampler.sampleKind(true, true));
        // Bloqueio parcial sem atingir required: SATURATED (nao confirma no CLI).
        assertEquals(1, StarvationSampler.sampleKind(true, false));
    }

    @Test
    void probesPeriodicallyWhilePoolActiveAndImmediatelyAfterIdle() {
        long interval = 1_000_000_000L;
        assertFalse(StarvationSampler.shouldProbe(false, 5_000_000_000L, Long.MIN_VALUE, interval));
        assertTrue(StarvationSampler.shouldProbe(true, 5_000_000_000L, Long.MIN_VALUE, interval));
        assertFalse(StarvationSampler.shouldProbe(true, 5_500_000_000L, 5_000_000_000L, interval));
        assertTrue(StarvationSampler.shouldProbe(true, 6_000_000_000L, 5_000_000_000L, interval));
        assertFalse(StarvationSampler.shouldProbe(true, 6_000_000_000L, 5_000_000_000L, 0L));
    }

    @Test
    void identifiesNativeBlockingIoFromCurrentJdkFrames() {
        // Frames atuais (JDK 17+): socket/arquivo/accept/connect/poll.
        assertTrue(nativeTop("sun.nio.ch.SocketDispatcher", "read0"));
        assertTrue(nativeTop("sun.nio.ch.SocketDispatcher", "readv0"));
        assertTrue(nativeTop("sun.nio.ch.SocketDispatcher", "write0"));
        assertTrue(nativeTop("sun.nio.ch.DatagramDispatcher", "readv0"));
        assertTrue(nativeTop("sun.nio.ch.FileDispatcherImpl", "read0"));
        assertTrue(nativeTop("sun.nio.ch.FileDispatcherImpl", "write0"));
        assertTrue(nativeTop("sun.nio.ch.Net", "accept"));
        assertTrue(nativeTop("sun.nio.ch.Net", "poll"));
        assertTrue(nativeTop("sun.nio.ch.Net", "connect0"));
        assertTrue(nativeTop("java.io.FileInputStream", "readBytes"));
        assertTrue(nativeTop("java.io.FileOutputStream", "writeBytes"));
        assertTrue(nativeTop("sun.nio.ch.UnixDomainSockets", "receive0"));
        assertTrue(nativeTop("sun.nio.ch.UnixDomainSockets", "send0"));
        // Seletor bloqueado: WEPoll (Windows), EPoll (Linux), KQueue (macOS).
        assertTrue(nativeTop("sun.nio.ch.WEPoll", "wait"));
        assertTrue(nativeTop("sun.nio.ch.EPoll", "wait"));
        assertTrue(nativeTop("sun.nio.ch.KQueue", "poll"));
        // Compatibilidade com nomes legados (JDK 8).
        assertTrue(nativeTop("java.net.SocketInputStream", "socketRead0"));
        // Negativos.
        assertFalse(nativeTop("java.lang.Thread", "sleep0"));
        assertFalse(nativeTop("java.lang.Thread", "start0"));
        // Metodo Java (nao nativo) com nome read: nao conta, mesmo em classe sun.nio.ch.
        assertFalse(StarvationSampler.isNativeBlockingIo(new StackTraceElement[] {
                new StackTraceElement("sun.nio.ch.FileDispatcherImpl", "read", null, 123)}));
        assertFalse(StarvationSampler.isNativeBlockingIo(new StackTraceElement[] {
                new StackTraceElement("sun.nio.ch.WEPoll", "wait", null, 54)}));
        assertFalse(StarvationSampler.isNativeBlockingIo(new StackTraceElement[0]));
        assertFalse(StarvationSampler.isNativeBlockingIo(null));
    }

    private static boolean nativeTop(String cls, String method) {
        return StarvationSampler.isNativeBlockingIo(new StackTraceElement[] {
                new StackTraceElement(cls, method, null, -2),
                new StackTraceElement("app.Work", "run", "Work.java", 10)});
    }

    @Test
    void recognizesIdlePoolWaitAndInternalThreadStartAsNonBlocking() {
        StackTraceElement[] idle = {
                new StackTraceElement("jdk.internal.misc.Unsafe", "park", null, -2),
                new StackTraceElement("java.util.concurrent.locks.LockSupport", "park", null, 84),
                new StackTraceElement("java.util.concurrent.ForkJoinPool", "awaitWork", null, 2000),
                new StackTraceElement("java.util.concurrent.ForkJoinPool", "runWorker", null, 1700)};
        assertTrue(StarvationSampler.isIdleStack(idle));
        StackTraceElement[] sleep = {
                new StackTraceElement("java.lang.Thread", "sleep", null, -2),
                new StackTraceElement("java.util.concurrent.ForkJoinPool", "awaitWork", null, 2000)};
        assertFalse(StarvationSampler.isIdleStack(sleep), "sleep da app nao e worker ocioso");

        StackTraceElement[] poolCompensation = {
                new StackTraceElement("java.lang.Thread", "start0", null, -2),
                new StackTraceElement("java.lang.Thread", "start", null, 1500),
                new StackTraceElement("java.util.concurrent.ForkJoinPool", "createWorker", null, 2000),
                new StackTraceElement("java.util.concurrent.ForkJoinPool", "tryCompensate", null, 1800),
                new StackTraceElement("java.util.concurrent.ForkJoinTask", "fork", null, 400),
                new StackTraceElement("app.Work", "run", "Work.java", 20)};
        assertTrue(StarvationSampler.isPoolInternalWait(poolCompensation));
        StackTraceElement[] appStartsThread = {
                new StackTraceElement("java.lang.Thread", "start0", null, -2),
                new StackTraceElement("java.lang.Thread", "start", null, 1500),
                new StackTraceElement("app.Work", "run", "Work.java", 20),
                new StackTraceElement("java.util.concurrent.ForkJoinTask", "doExec", null, 390)};
        assertFalse(StarvationSampler.isPoolInternalWait(appStartsThread),
                "Thread.start da propria app dentro de tarefa nao e espera interna do pool");

        Set<String> target = new LinkedHashSet<>();
        Set<String> source = new LinkedHashSet<>();
        for (int i = 1; i <= 8; i++) {
            source.add("ForkJoinPool.commonPool-worker-1|frame" + i);
        }
        StarvationSampler.addStacks(target, source);
        assertEquals(5, target.size(), "addStacks limita a MAX_STACKS");
    }

    @Test
    void countsRealCommonPoolWorkerBlockedInNativeSocketRead() throws Exception {
        int p = ForkJoinPool.commonPool().getParallelism();
        Assumptions.assumeTrue(p >= 1);
        try (ServerSocket server = new ServerSocket(0, p * 2, InetAddress.getLoopbackAddress())) {
            List<Socket> accepted = Collections.synchronizedList(new ArrayList<>());
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        accepted.add(server.accept()); // nunca escreve: cliente preso no read
                    }
                } catch (Exception ignored) {
                    // servidor fechado
                }
            }, "test-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
            int port = server.getLocalPort();
            CountDownLatch started = new CountDownLatch(p);
            CountDownLatch release = new CountDownLatch(1);
            for (int i = 0; i < p; i++) {
                ForkJoinPool.commonPool().execute(() -> {
                    started.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                        s.getInputStream().read();
                    } catch (Exception ignored) {
                        // fim do teste
                    }
                });
            }
            assertTrue(started.await(5, TimeUnit.SECONDS));
            release.countDown();
            try {
                long deadline = System.currentTimeMillis() + 8000;
                Set<String> stacks = new LinkedHashSet<>();
                int blocked = 0;
                while (System.currentTimeMillis() < deadline) {
                    stacks.clear();
                    blocked = StarvationSampler.captureBlocked(stacks);
                    if (blocked >= p && stacks.size() >= 1
                            && stacks.stream().anyMatch(s -> s.matches(
                                    "ForkJoinPool\\.commonPool-worker-[0-9]+\\|[^\n]*(read0|socketRead|SocketDispatcher)"))) {
                        break;
                    }
                    Thread.sleep(20);
                }
                assertTrue(blocked >= p, "todos os " + p + " workers em socket read nativo devem contar");
                assertTrue(stacks.stream().anyMatch(s -> s.startsWith("ForkJoinPool.commonPool-worker-")
                        && (s.contains("read0") || s.contains("socketRead") || s.contains("SocketDispatcher"))),
                        stacks.toString());
            } finally {
                for (Socket s : new ArrayList<>(accepted)) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
                server.close();
                try {
                    acceptor.join(1000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    @Test
    void ignoresOrdinaryThreadWithForgedWorkerName() throws Exception {
        // Identidade e por ForkJoinWorkerThread do commonPool, nao pelo nome da thread.
        CountDownLatch sleeping = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread fake = new Thread(() -> {
            sleeping.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "ForkJoinPool.commonPool-worker-99");
        fake.setDaemon(true);
        fake.start();
        try {
            assertTrue(sleeping.await(5, TimeUnit.SECONDS));
            long deadline = System.currentTimeMillis() + 500;
            Set<String> stacks = new LinkedHashSet<>();
            while (System.currentTimeMillis() < deadline) {
                stacks.clear();
                int blocked = StarvationSampler.captureBlocked(stacks);
                assertEquals(0, blocked, "thread comum renomeada nao e worker do commonPool: " + stacks);
                assertTrue(stacks.stream().noneMatch(s -> s.contains("worker-99")), stacks.toString());
                Thread.sleep(20);
            }
        } finally {
            release.countDown();
            fake.join(2000);
        }
    }

    @Test
    void doesNotCountBusyCpuWorkersAsBlocked() throws Exception {
        int p = ForkJoinPool.commonPool().getParallelism();
        Assumptions.assumeTrue(p >= 1);
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(p);
        CountDownLatch done = new CountDownLatch(p);
        for (int i = 0; i < p; i++) {
            ForkJoinPool.commonPool().execute(() -> {
                started.countDown();
                long x = 1;
                try {
                    while (!stop.get()) {
                        x = x * 31 + 17;
                        if (x == 0) {
                            break;
                        }
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            long deadline = System.currentTimeMillis() + 500;
            while (System.currentTimeMillis() < deadline) {
                Set<String> stacks = new LinkedHashSet<>();
                int blocked = StarvationSampler.captureBlocked(stacks);
                assertEquals(0, blocked, "workers em CPU pura nao contam bloqueados: " + stacks);
                Thread.sleep(20);
            }
        } finally {
            stop.set(true);
            assertTrue(done.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void samplerEmitsNoEpisodeOnPureCpuLoad(@TempDir Path dir) throws Exception {
        int p = ForkJoinPool.commonPool().getParallelism();
        Assumptions.assumeTrue(p > 1, "sampler desligado com parallelism=1");
        Path out = dir.resolve("cpu-only.jfr");
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(p);
        CountDownLatch done = new CountDownLatch(p);
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDStarvation.class).withoutThreshold();
            r.start();
            Config cfg = Config.load(
                    "starvation.interval=50ms,starvation.minDuration=200ms,starvation.maxEventInterval=200ms",
                    new Properties());
            StarvationSampler sampler = new StarvationSampler(cfg);
            sampler.start();
            for (int i = 0; i < p; i++) {
                ForkJoinPool.commonPool().execute(() -> {
                    started.countDown();
                    long x = 1;
                    try {
                        while (!stop.get()) {
                            x = x * 31 + 17;
                            if (x == 0) {
                                break;
                            }
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(started.await(5, TimeUnit.SECONDS));
            Thread.sleep(1600); // passa por 2 sondagens (~0 s e ~1 s) em CPU pura
            sampler.stop();
            stop.set(true);
            assertTrue(done.await(5, TimeUnit.SECONDS));
            r.stop();
        }
        List<RecordedEvent> events = starvationEvents(out);
        for (RecordedEvent e : events) {
            assertEquals(1, e.getInt("kind"), "CPU pura nao pode gerar BLOCKED_ALL: " + e);
        }
        assertTrue(events.isEmpty(), "CPU pura nao deve gerar episodio (nem SATURATED espurio): " + events.size());
    }

    @Test
    void samplerConfirmsNativeIoAfterCpuPhaseWithoutQueue(@TempDir Path dir) throws Exception {
        int p = ForkJoinPool.commonPool().getParallelism();
        Assumptions.assumeTrue(p > 1, "sampler desligado com parallelism=1");
        Path out = dir.resolve("cpu-then-socket.jfr");
        try (ServerSocket server = new ServerSocket(0, p * 2, InetAddress.getLoopbackAddress())) {
            List<Socket> accepted = Collections.synchronizedList(new ArrayList<>());
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        accepted.add(server.accept()); // nunca escreve
                    }
                } catch (Exception ignored) {
                    // servidor fechado
                }
            }, "test-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
            int port = server.getLocalPort();
            CyclicBarrier barrier = new CyclicBarrier(p);
            CountDownLatch done = new CountDownLatch(p);
            try (Recording r = new Recording()) {
                r.setDestination(out);
                r.setToDisk(true);
                r.enable(CpDStarvation.class).withoutThreshold();
                r.start();
                Config cfg = Config.load(
                        "starvation.interval=50ms,starvation.minDuration=200ms,starvation.maxEventInterval=200ms",
                        new Properties());
                StarvationSampler sampler = new StarvationSampler(cfg);
                sampler.start();
                for (int i = 0; i < p; i++) {
                    ForkJoinPool.commonPool().execute(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            // Fase CPU: consome a sondagem inicial; pool cheio sem fila.
                            long end = System.nanoTime() + 1_600_000_000L;
                            long x = 1;
                            while (System.nanoTime() < end) {
                                x = x * 31 + 17;
                                if (x == 0) {
                                    break;
                                }
                            }
                            // Transicao no mesmo periodo cheio: I/O nativo bloqueante.
                            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                                s.getInputStream().read();
                            } catch (Exception ignored) {
                                // fim do teste
                            }
                        } catch (Exception ignored) {
                            // fim do teste
                        } finally {
                            done.countDown();
                        }
                    });
                }
                // CPU 1,6 s + socket >= 3 s: a sondagem periodica (~1 s) precisa pegar o socket.
                Thread.sleep(4800);
                sampler.stop();
                for (Socket s : new ArrayList<>(accepted)) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
                server.close();
                assertTrue(done.await(5, TimeUnit.SECONDS));
                r.stop();
            } finally {
                for (Socket s : new ArrayList<>(accepted)) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    server.close();
                } catch (Exception ignored) {
                }
                try {
                    acceptor.join(1000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        List<RecordedEvent> events = starvationEvents(out);
        RecordedEvent blockedAll = null;
        for (RecordedEvent e : events) {
            if (e.getInt("kind") == 0) {
                blockedAll = e;
            }
        }
        assertTrue(blockedAll != null, "transicao CPU -> socket no mesmo periodo cheio deve gerar BLOCKED_ALL: " + events);
        assertTrue(blockedAll.getInt("samples") > 0, "samples > 0");
        assertTrue(blockedAll.getInt("blockedSamples") > 0, "blockedSamples > 0");
        int required = blockedAll.getInt("requiredBlockedWorkers");
        assertEquals(p >= 2 ? Math.max(1, Math.min(p - 1, (2 * p + 2) / 3)) : 0, required);
        assertTrue(blockedAll.getInt("blockedThreadCount") >= required,
                "pico " + blockedAll.getInt("blockedThreadCount") + " < required " + required);
        long blockedSamples = blockedAll.getInt("blockedSamples");
        long samples = blockedAll.getInt("samples");
        assertTrue(blockedSamples * 5 >= samples * 4,
                "episodio final deve ser sustentado (>=80%): " + blockedSamples + "/" + samples);
        String stacks = blockedAll.getString("blockedStacks");
        assertTrue(stacks != null && (stacks.contains("read0") || stacks.contains("socketRead")
                || stacks.contains("SocketDispatcher")), "blockedStacks sem frame de socket: " + stacks);
    }

    private static List<RecordedEvent> starvationEvents(Path out) throws Exception {
        List<RecordedEvent> events = new ArrayList<>();
        try (RecordingFile rf = new RecordingFile(out)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                if ("dev.commonpooldoctor.CpDStarvation".equals(e.getEventType().getName())) {
                    events.add(e);
                }
            }
        }
        return events;
    }
}

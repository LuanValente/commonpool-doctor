package dev.commonpooldoctor.agent;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.ForkJoinTask;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskListenerImplTest {
    @Test
    void recordsTaskOnHelpJoinCallerThreadWithCommonPoolKind(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("help-join.jfr");
        ForkJoinTask<?> task = ForkJoinTask.adapt(() -> { });
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDTaskExec.class).withoutThreshold();
            r.start();
            Config cfg = Config.load("task.eventMode=all", new Properties());
            TaskListenerImpl listener = new TaskListenerImpl(cfg);
            Thread caller = new Thread(() -> {
                listener.enter(task, null);
                try {
                    Thread.sleep(5L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                listener.exit(task);
            }, "http-nio-8080-exec-1");
            caller.start();
            caller.join();
            r.stop();
        }
        int events = 0;
        try (RecordingFile rf = new RecordingFile(out)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                if (!"dev.commonpooldoctor.CpDTaskExec".equals(e.getEventType().getName())) {
                    continue;
                }
                events++;
                assertEquals("http-nio-8080-exec-1", e.getThread().getJavaName());
                assertEquals(0, e.getInt("poolKind"), "help-join no caller deve entrar no escopo common");
                assertNotNull(e.getString("taskClass"));
                assertTrue(e.getString("taskClass").contains("ForkJoinTask"));
            }
        }
        assertEquals(1, events);
    }

    @Test
    void startEnabledEmitsTaskStartAndPairsShortExec(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("start-exec.jfr");
        ForkJoinTask<?> task = ForkJoinTask.adapt(() -> { });
        try (Recording r = new Recording()) {
            r.setDestination(out);
            r.setToDisk(true);
            r.enable(CpDTaskStart.class).withoutThreshold();
            r.enable(CpDTaskExec.class).withoutThreshold();
            r.start();
            Config cfg = Config.load("task.eventMode=sample,task.minDuration=10ms", new Properties());
            TaskListenerImpl listener = new TaskListenerImpl(cfg);
            Thread caller = new Thread(() -> {
                listener.enter(task, null);
                try {
                    Thread.sleep(2L); // abaixo de task.minDuration: so sai por causa de CpDTaskStart
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                listener.exit(task);
            }, "ForkJoinPool.commonPool-worker-1");
            caller.start();
            caller.join();
            r.stop();
        }
        int starts = 0;
        int execs = 0;
        long startMs = -1L;
        long execStartMs = -1L;
        try (RecordingFile rf = new RecordingFile(out)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                String name = e.getEventType().getName();
                if ("dev.commonpooldoctor.CpDTaskStart".equals(name)) {
                    starts++;
                    startMs = e.getLong("startEpochMillis");
                } else if ("dev.commonpooldoctor.CpDTaskExec".equals(name)) {
                    execs++;
                    execStartMs = e.getLong("startEpochMillis");
                }
            }
        }
        assertEquals(1, starts, "CpDTaskStart emitido no enter");
        assertEquals(1, execs, "CpDTaskExec emitido para toda tarefa quando CpDTaskStart esta habilitado");
        assertEquals(startMs, execStartMs, "pareamento start<->exec pelo mesmo startEpochMillis");
    }

    @Test
    void samplerCaptureCountsBlockedCommonWorkersAndStacks() throws Exception {
        assertEquals(0, StarvationSampler.requiredBlockedWorkers(1));
        assertEquals(1, StarvationSampler.requiredBlockedWorkers(2));
        assertEquals(2, StarvationSampler.requiredBlockedWorkers(3));
        assertEquals(5, StarvationSampler.requiredBlockedWorkers(7));
        assertEquals(1_431_655_765, StarvationSampler.requiredBlockedWorkers(Integer.MAX_VALUE));
        // Worker real do commonPool (identidade por ForkJoinWorkerThread, nao por nome).
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ForkJoinPool.commonPool().execute(
                () -> dev.commonpooldoctor.testapp.Blocker.sleepLoop(stop, done));
        try {
            long deadline = System.currentTimeMillis() + 2000L;
            int blocked = 0;
            Set<String> stacks = new LinkedHashSet<>();
            while (System.currentTimeMillis() < deadline) {
                stacks.clear();
                blocked = StarvationSampler.captureBlocked(stacks);
                if (blocked >= 1 && !stacks.isEmpty()) {
                    break;
                }
                Thread.sleep(10L);
            }
            assertTrue(blocked >= 1, "worker dormindo deve contar como bloqueado");
            assertTrue(stacks.stream().anyMatch(s -> s.startsWith("ForkJoinPool.commonPool-worker-")
                    && s.contains("Thread.sleep")), stacks.toString());
        } finally {
            stop.set(true);
            done.await(2, java.util.concurrent.TimeUnit.SECONDS);
        }
    }
}

package dev.commonpooldoctor.agent;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.ForkJoinTask;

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
}

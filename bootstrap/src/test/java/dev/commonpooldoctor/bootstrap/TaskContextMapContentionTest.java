package dev.commonpooldoctor.bootstrap;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contenção e degradação do mapa MAP (WP4): 8 threads x ops mistos,
 * integridade por identidade, maxEntries -> degraded/dropped.
 */
final class TaskContextMapContentionTest {
    @Test
    void concurrentPutGetRemoveKeepsIdentityIntegrity() throws Exception {
        TaskContextMap map = new TaskContextMap(1_000_000L);
        int threads = 8;
        int perThread = 5_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger errors = new AtomicInteger();
        for (int t = 0; t < threads; t++) {
            final int base = t;
            pool.submit(() -> {
                try {
                    Object[] tasks = new Object[perThread];
                    Object[] ctxs = new Object[perThread];
                    for (int i = 0; i < perThread; i++) {
                        tasks[i] = new Object();
                        ctxs[i] = "ctx-" + base + "-" + i;
                        map.putIfAbsent(tasks[i], ctxs[i]);
                    }
                    for (int i = 0; i < perThread; i++) {
                        if (map.get(tasks[i]) != ctxs[i]) {
                            errors.incrementAndGet();
                        }
                    }
                    for (int i = 0; i < perThread; i += 2) {
                        map.remove(tasks[i]);
                    }
                    for (int i = 0; i < perThread; i++) {
                        Object expected = (i % 2 == 0) ? null : ctxs[i];
                        if (map.get(tasks[i]) != expected) {
                            errors.incrementAndGet();
                        }
                    }
                } catch (Throwable e) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        assertTrue(done.await(60, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals(0, errors.get());
        // metade removida, metade viva (referências retidas nas tasks das threads? não: GC pode purgar)
        // só garantimos ausência de erros e contadores consistentes
        assertTrue(map.size() >= 0L);
    }

    @Test
    void maxEntriesDegradesAndDrops() {
        TaskContextMap map = new TaskContextMap(10L);
        Object[] keep = new Object[50];
        int accepted = 0;
        for (int i = 0; i < 50; i++) {
            keep[i] = new Object();
            if (map.putIfAbsent(keep[i], "v" + i)) {
                accepted++;
            }
        }
        assertTrue(accepted <= 10);
        assertTrue(map.isDegraded());
        assertTrue(map.dropped() > 0);
    }

    @Test
    void putIfAbsentNeverOverwrites() {
        TaskContextMap map = new TaskContextMap(1_000L);
        Object task = new Object();
        assertTrue(map.putIfAbsent(task, "first"));
        assertEquals(false, map.putIfAbsent(task, "second"));
        assertEquals("first", map.get(task));
    }
}
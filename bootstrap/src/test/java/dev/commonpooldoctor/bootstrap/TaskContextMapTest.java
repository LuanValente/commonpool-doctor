package dev.commonpooldoctor.bootstrap;

import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskContextMapTest {

    private static final class Task {
        @Override
        public int hashCode() {
            return 42;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Task;
        }
    }

    @Test
    void identityKeyIgnoresEqualsAndHashCode() {
        TaskContextMap map = new TaskContextMap(1000);
        Task a = new Task();
        Task b = new Task();
        assertTrue(map.putIfAbsent(a, "A"));
        assertTrue(map.putIfAbsent(b, "B"));
        assertEquals("A", map.get(a));
        assertEquals("B", map.get(b));
        assertFalse(map.putIfAbsent(a, "X"));
        assertEquals("A", map.get(a));
        assertEquals(2, map.size());
    }

    private static void gcBurst() {
        for (int i = 0; i < 8; i++) {
            System.gc();
            byte[] trash = new byte[1024 * 1024];
            trash[0] = (byte) i;
        }
    }

    @Test
    void removeReturnsPreviousValue() {
        TaskContextMap map = new TaskContextMap(1000);
        Object task = new Object();
        map.putIfAbsent(task, "S");
        assertEquals("S", map.remove(task));
        assertNull(map.get(task));
        assertEquals(0, map.size());
        assertNull(map.remove(task));
    }

    private WeakReference<Object> publishTransient(TaskContextMap map, String value) {
        WeakReference<Object> ref = new WeakReference<>(new Object());
        assertTrue(map.putIfAbsent(ref.get(), value));
        return ref;
    }

    @Test
    void entriesDisappearAfterGc() throws Exception {
        TaskContextMap map = new TaskContextMap(100_000);
        List<WeakReference<Object>> refs = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            refs.add(publishTransient(map, "S" + i));
        }
        // Publica num frame separado e descartado: nenhuma referencia forte pode
        // sobreviver ao helper (locals do metodo de teste segurariam os objetos).
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            gcBurst();
            map.purgeAll();
            if (refs.stream().allMatch(r -> r.get() == null)) {
                break;
            }
            Thread.sleep(50);
        }
        gcBurst();
        map.purgeAll();
        assertEquals(0, refs.stream().filter(r -> r.get() != null).count());
        assertEquals(0, map.size());
    }

    @Test
    void maxEntriesStopsPublishingAndDegrades() {
        TaskContextMap map = new TaskContextMap(3);
        List<Object> keep = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Object t = new Object();
            keep.add(t);
            assertTrue(map.putIfAbsent(t, "S"));
        }
        Object extra = new Object();
        assertFalse(map.putIfAbsent(extra, "S"));
        assertTrue(map.isDegraded());
        assertEquals(1, map.dropped());
        assertNotNull(map.get(keep.get(0)));
    }

    @Test
    void manyEntriesSurviveGrowth() {
        TaskContextMap map = new TaskContextMap(100_000);
        List<Object> keep = new ArrayList<>();
        for (int i = 0; i < 5_000; i++) {
            Object t = new Object();
            keep.add(t);
            assertTrue(map.putIfAbsent(t, "v" + i));
        }
        assertEquals(5_000, map.size());
        for (int i = 0; i < keep.size(); i += 499) {
            assertEquals("v" + i, map.get(keep.get(i)));
        }
    }
}

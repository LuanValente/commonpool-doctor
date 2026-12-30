package dev.commonpooldoctor.bootstrap;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Mapa identidade tarefa -> snapshot do modo MAP (doc 08 A).
 *
 * <p>Chave por identidade ({@code System.identityHashCode} + comparação
 * {@code ==} do referente; nunca {@code equals/hashCode} da tarefa), valor
 * {@code TraceSnapshot}/{@code EMPTY}. Entradas são {@link WeakReference} com
 * {@link ReferenceQueue}; expurgo incremental a cada 64 puts (drena até 16
 * refs) e expurgo total quando solicitado. Thread-safe: 64 listras, cada uma
 * com lock próprio e {@link HashMap} por identidade (modo MAP é degradado por
 * design, doc 09 §4 — corretude vence micro-otimização). Acima de
 * {@code maxEntries} o mapa para de publicar novos contextos, conta
 * {@code dropped} e sinaliza {@link #isDegraded()} (modo {@code MAP-DEGRADED}).</p>
 *
 * <p>Só tipos JDK; nenhum método propaga exceção.</p>
 */
public final class TaskContextMap {
    private static final int STRIPES = 64;

    private final Segment[] segments;
    private final long maxEntries;
    private final AtomicLong liveCount = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong putOps = new AtomicLong();
    private final ReferenceQueue<Object> queue = new ReferenceQueue<>();
    private volatile boolean degraded;

    public TaskContextMap(long maxEntries) {
        this.maxEntries = maxEntries > 0 ? maxEntries : 1_000_000L;
        this.segments = new Segment[STRIPES];
        for (int i = 0; i < STRIPES; i++) {
            segments[i] = new Segment();
        }
    }

    static final class Entry extends WeakReference<Object> {
        final int hash;
        final Object value;

        Entry(Object referent, int hash, Object value, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = hash;
            this.value = value;
        }
    }

    /** Chave por identidade sobre uma entrada; guarda a própria Entry para purge por instância. */
    private static final class IdKey {
        final Entry entry;

        IdKey(Entry entry) {
            this.entry = entry;
        }

        @Override
        public int hashCode() {
            return entry.hash;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof IdKey other)) {
                return false;
            }
            Object a = entry.get();
            Object b = other.entry.get();
            return a != null && a == b;
        }
    }

    private static final class Segment {
        final Object lock = new Object();
        final Map<IdKey, Entry> table = new HashMap<>();
    }

    private Segment segmentFor(int hash) {
        return segments[(hash & Integer.MAX_VALUE) % STRIPES];
    }

    /** Publica o contexto se a tarefa ainda não tem um. Nunca sobrescreve. */
    public boolean putIfAbsent(Object task, Object ctx) {
        try {
            if (task == null || ctx == null) {
                return false;
            }
            int hash = System.identityHashCode(task);
            Segment seg = segmentFor(hash);
            Entry probe = new Entry(task, hash, ctx, queue);
            synchronized (seg.lock) {
                if (seg.table.containsKey(new IdKey(probe))) {
                    return false;
                }
                if (liveCount.get() >= maxEntries) {
                    degraded = true;
                    dropped.incrementAndGet();
                    return false;
                }
                seg.table.put(new IdKey(probe), probe);
                liveCount.incrementAndGet();
            }
            maybePurgeIncremental();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public Object get(Object task) {
        try {
            if (task == null) {
                return null;
            }
            int hash = System.identityHashCode(task);
            Segment seg = segmentFor(hash);
            // Entry temporária só como chave de busca (não entra na fila).
            Entry probe = new Entry(task, hash, null, null);
            synchronized (seg.lock) {
                Entry e = seg.table.get(new IdKey(probe));
                return e == null ? null : e.value;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    public Object remove(Object task) {
        try {
            if (task == null) {
                return null;
            }
            int hash = System.identityHashCode(task);
            Segment seg = segmentFor(hash);
            Entry probe = new Entry(task, hash, null, null);
            synchronized (seg.lock) {
                Entry removed = seg.table.remove(new IdKey(probe));
                if (removed != null) {
                    liveCount.decrementAndGet();
                    return removed.value;
                }
                return null;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    public long size() {
        return liveCount.get();
    }

    public long dropped() {
        return dropped.get();
    }

    public boolean isDegraded() {
        return degraded;
    }

    /** Expurgo total: drena a fila inteira e remove referências já coletadas. */
    public void purgeAll() {
        try {
            Entry stale;
            while ((stale = (Entry) queue.poll()) != null) {
                removeEntryInstance(stale);
            }
            for (Segment seg : segments) {
                synchronized (seg.lock) {
                    int before = seg.table.size();
                    seg.table.values().removeIf(e -> e.get() == null);
                    int purged = before - seg.table.size();
                    if (purged > 0) {
                        liveCount.addAndGet(-purged);
                    }
                }
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private void removeEntryInstance(Entry stale) {
        try {
            Segment seg = segmentFor(stale.hash);
            synchronized (seg.lock) {
                Entry removed = seg.table.remove(new IdKey(stale));
                if (removed == stale) {
                    liveCount.decrementAndGet();
                }
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private void maybePurgeIncremental() {
        try {
            long ops = putOps.incrementAndGet();
            if ((ops & 63L) != 0L) {
                return;
            }
            int drained = 0;
            Entry stale;
            while (drained < 16 && (stale = (Entry) queue.poll()) != null) {
                removeEntryInstance(stale);
                drained++;
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }
}
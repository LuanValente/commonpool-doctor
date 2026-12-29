package dev.commonpooldoctor.bootstrap;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Mapa identidade tarefa -> snapshot do modo MAP (doc 08 A).
 *
 * <p>Chave por identidade ({@code System.identityHashCode} + comparação
 * {@code ==} do referente; nunca {@code equals/hashCode} da tarefa), valor
 * {@code TraceSnapshot}/{@code EMPTY}. Entradas são {@link WeakReference} com
 * {@link ReferenceQueue}; expurgo incremental a cada 64 puts (drena até 16
 * refs) e expurgo total quando a tabela passa de
 * {@code max(64, 2 * tamanhoVivo)}. Thread-safe sem lock global: 64 listras,
 * cada uma tabela de potência de 2 com open addressing e {@code putIfAbsent}
 * por CAS; crescimento raro sob lock da listra. Acima de {@code maxEntries}
 * o mapa para de publicar novos contextos, conta {@code dropped} e sinaliza
 * {@link #isDegraded()} (modo {@code MAP-DEGRADED}).</p>
 *
 * <p>Só tipos JDK; nenhum método propaga exceção.</p>
 */
public final class TaskContextMap {
    private static final int STRIPES = 64;
    private static final int INITIAL_CAPACITY = 64;
    private static final double LOAD_FACTOR = 0.75;
    private static final Entry TOMBSTONE = new Entry(null, 0, null, 0, null);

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
            segments[i] = new Segment(INITIAL_CAPACITY);
        }
    }

    static final class Entry extends WeakReference<Object> {
        final int hash;
        final Object value;
        final int stripe;

        Entry(Object referent, int hash, Object value, int stripe, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = hash;
            this.value = value;
            this.stripe = stripe;
        }
    }

    private static final class Segment {
        volatile AtomicReferenceArray<Entry> table;
        final AtomicLong live = new AtomicLong();
        final AtomicLong used = new AtomicLong(); // live + tombstones
        final Object growLock = new Object();

        Segment(int capacity) {
            this.table = new AtomicReferenceArray<>(capacity);
        }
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
            if (get(task) != null) {
                return false;
            }
            if (liveCount.get() >= maxEntries) {
                degraded = true;
                dropped.incrementAndGet();
                return false;
            }
            boolean inserted = putInto(seg, task, hash, ctx);
            if (inserted) {
                liveCount.incrementAndGet();
                seg.live.incrementAndGet();
            }
            maybePurgeIncremental();
            return inserted;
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
            AtomicReferenceArray<Entry> tab = seg.table;
            int mask = tab.length() - 1;
            int idx = hash & mask;
            for (int probe = 0; probe < tab.length(); probe++) {
                Entry e = tab.get(idx);
                if (e == null) {
                    return null;
                }
                if (e != TOMBSTONE && e.get() == task) {
                    return e.value;
                }
                idx = (idx + 1) & mask;
            }
            return null;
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
            Object removed = removeFrom(seg, task);
            if (removed != null) {
                liveCount.decrementAndGet();
                seg.live.decrementAndGet();
            }
            return removed;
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

    /** Expurgo total: drena a fila inteira e encolhe listras muito vazias. */
    public void purgeAll() {
        try {
            int drained = 0;
            Entry stale;
            while ((stale = (Entry) queue.poll()) != null) {
                if (removeEntryInstance(stale)) {
                    drained++;
                }
            }
            if (drained > 0) {
                // encolher é opcional para corretude; só fazemos se a listra está quase vazia
                for (Segment seg : segments) {
                    if (seg.live.get() == 0 && seg.table.length() > INITIAL_CAPACITY) {
                        synchronized (seg.growLock) {
                            if (seg.live.get() == 0 && seg.table.length() > INITIAL_CAPACITY) {
                                seg.table = new AtomicReferenceArray<>(INITIAL_CAPACITY);
                                seg.used.set(0);
                            }
                        }
                    }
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
                if (removeEntryInstance(stale)) {
                    drained++;
                }
            }
            long live = liveCount.get();
            if (live > Math.max(64L, 2L * Math.max(live, 1L))) {
                purgeAll();
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private boolean putInto(Segment seg, Object task, int hash, Object ctx) {
        while (true) {
            AtomicReferenceArray<Entry> tab = seg.table;
            int mask = tab.length() - 1;
            int idx = hash & mask;
            int firstTombstone = -1;
            for (int probe = 0; probe < tab.length(); probe++) {
                Entry e = tab.get(idx);
                if (e == null) {
                    int target = firstTombstone >= 0 ? firstTombstone : idx;
                    Entry entry = new Entry(task, hash, ctx, stripeIndex(seg), queue);
                    if (tab.compareAndSet(target, tab.get(target), entry)) {
                        if (firstTombstone >= 0) {
                            // reusou tombstone: used não muda
                        } else {
                            seg.used.incrementAndGet();
                        }
                        maybeGrow(seg);
                        return true;
                    }
                    break; // perdeu a corrida: tenta de novo com a tabela atual
                }
                if (e == TOMBSTONE) {
                    if (firstTombstone < 0) {
                        firstTombstone = idx;
                    }
                } else if (e.get() == task) {
                    return false; // já presente (outra thread publicou)
                } else if (e.get() == null) {
                    // referente já coletado mas ainda não expurgado: trata como tombstone
                    tab.compareAndSet(idx, e, TOMBSTONE);
                    if (firstTombstone < 0) {
                        firstTombstone = idx;
                    }
                }
                idx = (idx + 1) & mask;
            }
            // tabela cheia ou corrida perdida: cresce (se cheio de verdade) e repete
            if (!maybeGrow(seg)) {
                // recomeça a sondagem na mesma tabela (corrida perdida)
                continue;
            }
        }
    }

    private int stripeIndex(Segment seg) {
        for (int i = 0; i < segments.length; i++) {
            if (segments[i] == seg) {
                return i;
            }
        }
        return 0;
    }

    private Object removeFrom(Segment seg, Object task) {
        while (true) {
            AtomicReferenceArray<Entry> tab = seg.table;
            int mask = tab.length() - 1;
            int hash = System.identityHashCode(task);
            int idx = hash & mask;
            for (int probe = 0; probe < tab.length(); probe++) {
                Entry e = tab.get(idx);
                if (e == null) {
                    return null;
                }
                if (e != TOMBSTONE && e.get() == task) {
                    if (tab.compareAndSet(idx, e, TOMBSTONE)) {
                        return e.value;
                    }
                    break;
                }
                idx = (idx + 1) & mask;
            }
        }
    }

    private boolean removeEntryInstance(Entry stale) {
        try {
            Segment seg = segments[Math.min(stale.stripe, segments.length - 1)];
            AtomicReferenceArray<Entry> tab = seg.table;
            int mask = tab.length() - 1;
            int idx = stale.hash & mask;
            for (int probe = 0; probe < tab.length(); probe++) {
                Entry e = tab.get(idx);
                if (e == null) {
                    return false;
                }
                if (e == stale) {
                    if (tab.compareAndSet(idx, e, TOMBSTONE)) {
                        liveCount.decrementAndGet();
                        seg.live.decrementAndGet();
                        return true;
                    }
                    return false;
                }
                idx = (idx + 1) & mask;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean maybeGrow(Segment seg) {
        long used = seg.used.get();
        int cap = seg.table.length();
        if (used < (long) (cap * LOAD_FACTOR)) {
            return false;
        }
        synchronized (seg.growLock) {
            AtomicReferenceArray<Entry> old = seg.table;
            if (seg.used.get() < (long) (old.length() * LOAD_FACTOR)) {
                return false;
            }
            AtomicReferenceArray<Entry> bigger = new AtomicReferenceArray<>(old.length() * 2);
            int mask = bigger.length() - 1;
            long live = 0;
            for (int i = 0; i < old.length(); i++) {
                Entry e = old.get(i);
                if (e != null && e != TOMBSTONE && e.get() != null) {
                    int idx = e.hash & mask;
                    while (bigger.get(idx) != null) {
                        idx = (idx + 1) & mask;
                    }
                    bigger.set(idx, e);
                    live++;
                }
            }
            seg.table = bigger;
            seg.used.set(live);
            seg.live.set(live);
            return true;
        }
    }
}

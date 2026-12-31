package dev.commonpooldoctor.agent;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sampler daemon de starvation do commonPool (doc 06 §5).
 *
 * <p>Thread {@code Thread} simples (nunca um ForkJoinPool), nome
 * {@code commonpool-doctor-sampler}. A cada {@code starvation.interval} lê os
 * contadores do pool e classifica o episódio como CANDIDATO: a confirmação por
 * eventos (bloqueios JFR de >= parallelism-1 workers sobrepostos, D-22) é feita
 * pelo CLI na análise do recording; o sampler não vê eventos JFR e nunca transforma
 * classes de bloqueio. Classifica:
 * <ul>
 *   <li><b>BLOCKED_ALL</b>: {@code active >= 1 && running == 0 && queued > 0};</li>
 *   <li><b>SATURATED</b>: {@code active >= parallelism && parallelism > 1 && queuedTask > 0}.</li>
 * </ul>
 * Histerese: o episódio termina após 2 amostras consecutivas fora da condição.
 * Duração mínima {@code starvation.minDuration} (default 2× intervalo) para
 * virar evento; episódios longos reemitem {@code partial=true} a cada
 * {@code starvation.maxEventInterval}. {@code parallelism == 1} nunca emite
 * (não há workers extras). Nunca lança; a thread morre no shutdown.</p>
 */
final class StarvationSampler implements Runnable {
    private static final int KIND_BLOCKED_ALL = 0;
    private static final int KIND_SATURATED = 1;
    private static final int MAX_STACKS = 5;
    private static final int MAX_STACK_FRAMES = 6;
    private static final int MAX_STACK_CHARS = 320;

    private final Config cfg;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private volatile Thread thread;

    StarvationSampler(Config cfg) {
        this.cfg = cfg;
    }

    void start() {
        try {
            Thread t = new Thread(this, "commonpool-doctor-sampler");
            t.setDaemon(true);
            thread = t;
            t.start();
        } catch (Throwable ignored) {
            // sem sampler: app segue
        }
    }

    void stop() {
        try {
            running.set(false);
            Thread t = thread;
            if (t != null) {
                t.interrupt();
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    boolean isRunning() {
        try {
            return running.get() && thread != null && thread.isAlive();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Sampler efetivamente ligado: thread viva. */
    boolean enabled() {
        return isRunning();
    }

    @Override
    public void run() {
        try {
            loop();
        } catch (Throwable ignored) {
            // sampler morreu; app segue sem episódios
        }
    }

    private void loop() {
        long interval = Math.max(10L, cfg.starvationIntervalMs());
        long minDuration = Math.max(1L, cfg.starvationMinDurationMs());
        long maxEventInterval = Math.max(1L, cfg.starvationMaxEventIntervalMs());
        ForkJoinPool pool;
        try {
            pool = ForkJoinPool.commonPool();
        } catch (Throwable t) {
            return;
        }
        if (pool.getParallelism() <= 1) {
            // DET-12: parallelism=1 não tem starvation de workers.
            sleepQuietly(interval);
            return;
        }

        long episodeStart = 0L;
        int kind = -1;
        int peakQueued = 0;
        int peakPoolSize = 0;
        int activeAtPeak = 0;
        int runningAtPeak = 0;
        long stealAtStart = 0L;
        long lastPartialAt = 0L;
        int falseStreak = 0;
        long lastTrueAt = 0L;
        boolean everQueued = false;
        // Amostras do episodio: pico de workers bloqueados e assinaturas distintas.
        java.util.Set<String> episodeStacks = new java.util.LinkedHashSet<>();
        int peakBlockedThreads = 0;
        int sampleCount = 0;
        int blockedSampleCount = 0;

        while (running.get()) {
            int parallelism = 0;
            int poolSize = 0;
            int active = 0;
            int runningNow = 0;
            long queuedTask = 0L;
            long queuedSubmission = 0L;
            long steal = 0L;
            try {
                parallelism = pool.getParallelism();
                poolSize = pool.getPoolSize();
                active = pool.getActiveThreadCount();
                runningNow = pool.getRunningThreadCount();
                queuedTask = pool.getQueuedTaskCount();
                queuedSubmission = pool.getQueuedSubmissionCount();
                steal = pool.getStealCount();
            } catch (Throwable t) {
                sleepQuietly(interval);
                continue;
            }
            long queuedLong = queuedTask + queuedSubmission;
            int queued = queuedLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) queuedLong;
            int sampleKind;
            // Rodada 3 (N1+B4): sob HTTP+help-join a fila zera entre amostras
            // (o caller drena). Mantem a janela aberta se a fila ja foi >0 na
            // janela e workers seguem nao-produtivos (running < parallelism).
            if (queued > 0) {
                everQueued = true;
            }
            // Doc 06 s5 exige fila; sob HTTP+help-join a fila fica ~0 (caller
            // drena) mas os workers seguem presos em bloqueio. Aceitar tambem
            // "nao-produtivo sustentado": running < parallelism com active alto
            // (workers existem e estao em tarefa) por >= minDuration.
            boolean nonProductive = runningNow < parallelism && parallelism > 1
                    && (queued > 0 || active >= 1);
            if (!nonProductive) {
                sampleKind = -1;
            } else if (runningNow == 0) {
                sampleKind = KIND_BLOCKED_ALL;
            } else {
                sampleKind = KIND_SATURATED;
            }
            long now = System.currentTimeMillis();

            if (sampleKind >= 0) {
                falseStreak = 0;
                lastTrueAt = now;
                if (kind < 0) {
                    everQueued = queued > 0;
                    kind = sampleKind;
                    episodeStart = now;
                    stealAtStart = steal;
                    lastPartialAt = now;
                    peakQueued = queued;
                    peakPoolSize = poolSize;
                    activeAtPeak = active;
                    runningAtPeak = runningNow;
                    episodeStacks.clear();
                    peakBlockedThreads = 0;
                    sampleCount = 0;
                    blockedSampleCount = 0;
                } else if (sampleKind != kind) {
                    // N1: não fecha/reabre; mantém o episódio e promove o kind
                    // ao mais severo observado na janela (BLOCKED_ALL > SATURATED).
                    if (sampleKind < kind) {
                        kind = sampleKind;
                    }
                    peakQueued = Math.max(peakQueued, queued);
                    peakPoolSize = Math.max(peakPoolSize, poolSize);
                    activeAtPeak = Math.max(activeAtPeak, active);
                    runningAtPeak = Math.max(runningAtPeak, runningNow);
                } else {
                    peakQueued = Math.max(peakQueued, queued);
                    peakPoolSize = Math.max(peakPoolSize, poolSize);
                    activeAtPeak = Math.max(activeAtPeak, active);
                    runningAtPeak = Math.max(runningAtPeak, runningNow);
                }
                int required = requiredBlockedWorkers(parallelism);
                int blockedNow = captureBlocked(episodeStacks);
                sampleCount++;
                if (required > 0 && blockedNow >= required) {
                    blockedSampleCount++;
                }
                if (blockedNow > peakBlockedThreads) {
                    peakBlockedThreads = blockedNow;
                }
                if (kind >= 0 && now - lastPartialAt >= maxEventInterval
                        && now - episodeStart >= minDuration) {
                    emit(episodeStart, now, kind, peakQueued, parallelism, peakPoolSize,
                            activeAtPeak, runningAtPeak, steal - stealAtStart, true, minDuration,
                            sampleCount, blockedSampleCount, peakBlockedThreads, required, episodeStacks);
                    lastPartialAt = now;
                }
            } else if (kind >= 0) {
                falseStreak++;
                // Rodada 3 (N1): sob carga HTTP real a condicao oscila entre
                // amostras (fila drena e volta). Fechar so apos 3 amostras
                // falsas OU > 3x o intervalo desde a ultima amostra verdadeira
                // evita fragmentar episodios de ~100-600 ms em lampejos < minDuration.
                boolean stale = (now - lastTrueAt) > Math.max(8L * interval, 300L);
                if (falseStreak >= 8 || stale) {
                    emit(episodeStart, now, kind, peakQueued, parallelism, peakPoolSize,
                            activeAtPeak, runningAtPeak, steal - stealAtStart, false, minDuration,
                            sampleCount, blockedSampleCount, peakBlockedThreads,
                            requiredBlockedWorkers(parallelism), episodeStacks);
                    kind = -1;
                    everQueued = false;
                    episodeStart = 0L;
                    falseStreak = 0;
                }
            }
            sleepQuietly(interval);
        }
        // shutdown com episódio aberto: emite o que houver (se durar o mínimo)
        if (kind >= 0) {
            try {
                int p = pool.getParallelism();
                emit(episodeStart, System.currentTimeMillis(), kind, peakQueued,
                        p, peakPoolSize, activeAtPeak, runningAtPeak,
                        pool.getStealCount() - stealAtStart, false, minDuration,
                        sampleCount, blockedSampleCount, peakBlockedThreads,
                        requiredBlockedWorkers(p), episodeStacks);
            } catch (Throwable ignored) {
                // nunca propaga
            }
        }
    }

    private void emit(long start, long end, int kind, int peakQueued, int parallelism,
                      int peakPoolSize, int activeAtPeak, int runningAtPeak,
                      long stealDelta, boolean partial, long minDuration,
                      int samples, int blockedSamples, int blockedThreads,
                      int requiredWorkers, java.util.Set<String> stacks) {
        try {
            long duration = Math.max(0L, end - start);
            if (duration < minDuration) {
                return;
            }
            CpDStarvation event = new CpDStarvation();
            if (!event.isEnabled()) {
                return;
            }
            event.startEpochMillis = start;
            event.durationMillis = duration;
            event.kind = kind;
            event.peakQueued = peakQueued;
            event.parallelism = parallelism;
            event.poolSize = peakPoolSize;
            event.activeAtPeak = activeAtPeak;
            event.runningAtPeak = runningAtPeak;
            event.stealDelta = Math.max(0L, stealDelta);
            event.partial = partial;
            event.samples = samples;
            event.blockedSamples = blockedSamples;
            event.blockedThreadCount = blockedThreads;
            event.requiredBlockedWorkers = requiredWorkers;
            event.blockedStacks = joinStacks(stacks);
            event.commit();
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private static String joinStacks(java.util.Set<String> stacks) {
        if (stacks == null || stacks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String s : stacks) {
            if (s == null || s.isEmpty()) {
                continue;
            }
            if (n > 0) {
                sb.append('\n');
            }
            sb.append(s);
            if (++n >= MAX_STACKS) {
                break;
            }
        }
        return sb.toString();
    }

    /** Limiar do CLI (max(1, min(p-1, ceil(2p/3))) para p >= 2; 0 para p <= 1). */
    static int requiredBlockedWorkers(int parallelism) {
        if (parallelism <= 1) {
            return 0;
        }
        // Aritmetica em long: 2 * parallelism estoura int para parallelism > ~1.07e9.
        long twoThirdsCeil = (2L * parallelism + 2L) / 3L;
        return (int) Math.max(1L, Math.min((long) parallelism - 1L, twoThirdsCeil));
    }

    /**
     * Captura, numa amostra de episodio ativo, quantos workers do commonPool
     * estrito estao bloqueados (WAITING/TIMED_WAITING/BLOCKED, fora de awaitWork)
     * e ate MAX_STACKS assinaturas distintas no formato {@code worker|frames}.
     * Nunca lanca; custo so durante episodios ativos.
     */
    static int captureBlocked(java.util.Set<String> stacks) {
        try {
            java.util.Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
            int blocked = 0;
            for (java.util.Map.Entry<Thread, StackTraceElement[]> en : all.entrySet()) {
                Thread t = en.getKey();
                String name;
                try {
                    name = t.getName();
                } catch (Throwable ignored) {
                    continue;
                }
                if (!isCommonWorkerName(name)) {
                    continue;
                }
                Thread.State state = t.getState();
                if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING
                        && state != Thread.State.BLOCKED) {
                    continue;
                }
                StackTraceElement[] trace = en.getValue();
                if (trace == null || trace.length == 0 || isIdleStack(trace)) {
                    continue;
                }
                blocked++;
                if (stacks != null && stacks.size() < MAX_STACKS) {
                    stacks.add(name + "|" + signature(trace));
                }
            }
            return blocked;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isCommonWorkerName(String name) {
        if (name == null || !name.startsWith("ForkJoinPool.commonPool-worker-")) {
            return false;
        }
        String suffix = name.substring("ForkJoinPool.commonPool-worker-".length());
        if (suffix.isEmpty()) {
            return false;
        }
        for (int i = 0; i < suffix.length(); i++) {
            if (!Character.isDigit(suffix.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIdleStack(StackTraceElement[] trace) {
        String top = trace[0].getMethodName();
        if (top.contains("sleep")) {
            return false;
        }
        for (int i = 0; i < Math.min(4, trace.length); i++) {
            if (trace[i].getMethodName().contains("awaitWork")) {
                return true;
            }
        }
        return false;
    }

    /** Top frames significativos: pula runWorker/awaitWork/Thread.run; trunca em MAX_STACK_CHARS. */
    private static String signature(StackTraceElement[] trace) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (StackTraceElement f : trace) {
            String cls = f.getClassName();
            if (cls == null) {
                continue;
            }
            if (cls.startsWith("java.util.concurrent.ForkJoinPool")
                    || cls.startsWith("java.util.concurrent.ForkJoinWorkerThread")) {
                continue;
            }
            if ("java.lang.Thread".equals(cls) && "run".equals(f.getMethodName())) {
                continue;
            }
            if (n > 0) {
                sb.append(" <- ");
            }
            sb.append(cls).append('.').append(f.getMethodName());
            if (f.getLineNumber() >= 0) {
                sb.append(':').append(f.getLineNumber());
            }
            if (++n >= MAX_STACK_FRAMES) {
                break;
            }
        }
        if (n == 0) {
            StackTraceElement f = trace[0];
            sb.append(f.getClassName()).append('.').append(f.getMethodName());
        }
        String s = sb.toString();
        return s.length() > MAX_STACK_CHARS ? s.substring(0, MAX_STACK_CHARS) : s;
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(Math.max(1L, millis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }
}
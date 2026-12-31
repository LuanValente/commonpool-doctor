package dev.commonpooldoctor.agent;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sampler daemon de starvation do commonPool (doc 06 §5).
 *
 * <p>Thread {@code Thread} simples (nunca um ForkJoinPool), nome
 * {@code commonpool-doctor-sampler}. A cada {@code starvation.interval} lê os
 * contadores do pool e classifica o episodio como CANDIDATO: a confirmacao final
 * e feita pelo CLI na analise do recording; o sampler nao ve eventos JFR e nunca
 * transforma classes de bloqueio.</p>
 *
 * <p>Evidencia por amostragem (D-37): conta workers do commonPool bloqueados em
 * WAITING/TIMED_WAITING/BLOCKED fora de awaitWork, ou em RUNNABLE com topo de
 * pilha nativo de E/S (socket/arquivo/canal/poll). Fora de episodio ativo a
 * coleta roda no maximo uma vez a cada ~1 s enquanto ha worker ativo
 * ({@code shouldProbe}); dentro de episodio ativo roda a cada amostra. Assim o
 * custo de {@code Thread.getAllStackTraces()} fica limitado mesmo em pool cheio
 * de CPU. A sondagem periodica cobre tambem a transicao CPU -> I/O nativo sem
 * fila (o contador de running do pool nao distingue mais isso no JDK 25+).</p>
 *
 * <p>Classificacao pela evidencia, sem usar {@code running == 0} como prova
 * (no JDK 25+ {@code getRunningThreadCount()} retorna 0 mesmo com workers em
 * CPU): {@code BLOCKED_ALL} quando a evidencia mostra bloqueados >= required;
 * {@code SATURATED} quando ha bloqueio parcial sem atingir o limiar.</p>
 *
 * <p>Histerese: o episodio termina apos 8 amostras consecutivas fora da
 * condicao ou mais de max(8x intervalo, 300 ms) sem amostra verdadeira.
 * Duracao minima {@code starvation.minDuration} (default 2x intervalo) para
 * virar evento; episodios longos reemitem {@code partial=true} a cada
 * {@code starvation.maxEventInterval}. {@code parallelism == 1} nunca emite
 * (nao ha workers extras). Nunca lanca; a thread morre no shutdown.</p>
 */
final class StarvationSampler implements Runnable {
    private static final int KIND_BLOCKED_ALL = 0;
    private static final int KIND_SATURATED = 1;
    private static final int MAX_STACKS = 5;
    private static final int MAX_STACK_FRAMES = 6;
    private static final int MAX_STACK_CHARS = 320;
    private static final long PROBE_INTERVAL_NANOS = 1_000_000_000L;
    private static final long NONE = Long.MIN_VALUE;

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
            // sampler morreu; app segue sem episodios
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
            // DET-12: parallelism=1 nao tem starvation de workers.
            sleepQuietly(interval);
            return;
        }

        long intervalNanos = interval * 1_000_000L;
        long minDurationNanos = minDuration * 1_000_000L;
        long maxEventIntervalNanos = maxEventInterval * 1_000_000L;
        // Fora de episodio ativo, coleta no maximo uma vez por ~1 s (ou 4 intervalos).
        long probeIntervalNanos = Math.max(PROBE_INTERVAL_NANOS, 4L * intervalNanos);
        long staleNanos = Math.max(8L * intervalNanos, 300_000_000L);

        long startNanos = NONE;
        long startEpochMs = 0L;
        int kind = -1;
        int peakQueued = 0;
        int peakPoolSize = 0;
        int activeAtPeak = 0;
        int runningAtPeak = 0;
        long stealAtStart = 0L;
        long lastPartialNanos = NONE;
        int falseStreak = 0;
        long lastTrueNanos = NONE;
        long lastProbeNanos = NONE;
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
            int queued = queuedLong > Integer.MAX_VALUE ? Integer.MAX_VALUE
                    : (int) Math.max(0L, queuedLong);
            long nowNanos = System.nanoTime();
            int required = requiredBlockedWorkers(parallelism);

            // Ha atividade no pool: pode haber workers presos (inclusive em I/O nativo,
            // que o contador do pool pode contar como running). Fora de episodio a
            // coleta e limitada por shouldProbe (1x/~1s); com episodio aberto, toda amostra
            // evidencia para manter blockedSamples fiel.
            boolean suspicious = parallelism > 1 && active >= 1;
            boolean probe = shouldProbe(suspicious, nowNanos, lastProbeNanos, probeIntervalNanos);
            boolean needEvidence = kind >= 0 || probe;
            java.util.Set<String> observedStacks = needEvidence
                    ? new java.util.LinkedHashSet<String>() : null;
            int blockedNow = needEvidence ? captureBlocked(observedStacks) : 0;
            if (needEvidence && blockedNow < 0) {
                // Falha na coleta nao e "zero bloqueados": ignora o tick para nao
                // rebaixar a razao do episodio com uma amostra falsa. Se o episodio
                // estava aberto e a falha persiste alem do stale, fecha por tempo
                // (nao fica aberto ate o shutdown).
                if (kind >= 0 && (nowNanos - lastTrueNanos) > staleNanos) {
                    emit(startEpochMs, durationMs(startNanos, nowNanos), kind, peakQueued,
                            parallelism, peakPoolSize, activeAtPeak, runningAtPeak,
                            steal - stealAtStart, false, minDuration, sampleCount,
                            blockedSampleCount, peakBlockedThreads, required, episodeStacks);
                    kind = -1;
                    startNanos = NONE;
                    startEpochMs = 0L;
                    falseStreak = 0;
                    lastTrueNanos = NONE;
                }
                sleepQuietly(interval);
                continue;
            }
            if (needEvidence) {
                lastProbeNanos = nowNanos;
            }
            boolean blockedEnough = required > 0 && blockedNow >= required;
            boolean nonProductive = parallelism > 1
                    && (blockedEnough || (blockedNow > 0 && active >= 1));
            int sampleKind = sampleKind(nonProductive, blockedEnough);

            if (sampleKind >= 0) {
                falseStreak = 0;
                lastTrueNanos = nowNanos;
                if (kind < 0) {
                    kind = sampleKind;
                    startNanos = nowNanos;
                    startEpochMs = System.currentTimeMillis();
                    stealAtStart = steal;
                    lastPartialNanos = nowNanos;
                    peakQueued = queued;
                    peakPoolSize = poolSize;
                    activeAtPeak = active;
                    runningAtPeak = runningNow;
                    episodeStacks.clear();
                    peakBlockedThreads = 0;
                    sampleCount = 0;
                    blockedSampleCount = 0;
                } else {
                    // N1: nao fecha/reabre; mantem o episodio e promove o kind
                    // ao mais severo observado na janela (BLOCKED_ALL > SATURATED).
                    if (sampleKind < kind) {
                        kind = sampleKind;
                    }
                    peakQueued = Math.max(peakQueued, queued);
                    peakPoolSize = Math.max(peakPoolSize, poolSize);
                    activeAtPeak = Math.max(activeAtPeak, active);
                    runningAtPeak = Math.max(runningAtPeak, runningNow);
                }
                addStacks(episodeStacks, observedStacks);
                sampleCount++;
                if (blockedEnough) {
                    blockedSampleCount++;
                }
                if (blockedNow > peakBlockedThreads) {
                    peakBlockedThreads = blockedNow;
                }
                if (nowNanos - lastPartialNanos >= maxEventIntervalNanos
                        && nowNanos - startNanos >= minDurationNanos) {
                    emit(startEpochMs, durationMs(startNanos, nowNanos), kind, peakQueued,
                            parallelism, peakPoolSize, activeAtPeak, runningAtPeak,
                            steal - stealAtStart, true, minDuration, sampleCount,
                            blockedSampleCount, peakBlockedThreads, required, episodeStacks);
                    lastPartialNanos = nowNanos;
                }
            } else if (kind >= 0) {
                falseStreak++;
                boolean stale = (nowNanos - lastTrueNanos) > staleNanos;
                if (falseStreak >= 8 || stale) {
                    emit(startEpochMs, durationMs(startNanos, nowNanos), kind, peakQueued,
                            parallelism, peakPoolSize, activeAtPeak, runningAtPeak,
                            steal - stealAtStart, false, minDuration, sampleCount,
                            blockedSampleCount, peakBlockedThreads, required, episodeStacks);
                    kind = -1;
                    startNanos = NONE;
                    startEpochMs = 0L;
                    falseStreak = 0;
                    lastTrueNanos = NONE;
                }
            }
            sleepQuietly(interval);
        }
        // shutdown com episodio aberto: emite o que houver (se durar o minimo)
        if (kind >= 0) {
            try {
                int p = pool.getParallelism();
                emit(startEpochMs, durationMs(startNanos, System.nanoTime()), kind, peakQueued,
                        p, peakPoolSize, activeAtPeak, runningAtPeak,
                        pool.getStealCount() - stealAtStart, false, minDuration,
                        sampleCount, blockedSampleCount, peakBlockedThreads,
                        requiredBlockedWorkers(p), episodeStacks);
            } catch (Throwable ignored) {
                // nunca propaga
            }
        }
    }

    private static long durationMs(long startNanos, long endNanos) {
        if (startNanos == NONE || endNanos < startNanos) {
            return 0L;
        }
        return (endNanos - startNanos) / 1_000_000L;
    }

    private void emit(long startEpochMs, long durationMs, int kind, int peakQueued, int parallelism,
                      int peakPoolSize, int activeAtPeak, int runningAtPeak,
                      long stealDelta, boolean partial, long minDuration,
                      int samples, int blockedSamples, int blockedThreads,
                      int requiredWorkers, java.util.Set<String> stacks) {
        try {
            if (durationMs < minDuration) {
                return;
            }
            CpDStarvation event = new CpDStarvation();
            if (!event.isEnabled()) {
                return;
            }
            event.startEpochMillis = startEpochMs;
            event.durationMillis = durationMs;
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
     * Captura, numa amostra, quantos workers do commonPool estrito estao bloqueados
     * (WAITING/TIMED_WAITING/BLOCKED fora de awaitWork e de espera interna do pool,
     * ou RUNNABLE em I/O nativo bloqueante como socket/arquivo) e ate MAX_STACKS
     * assinaturas distintas no formato {@code worker|frames}. Retorna -1 em falha
     * (indistinguivel de zero se retornasse 0). Nunca lanca.
     */
    static int captureBlocked(java.util.Set<String> stacks) {
        try {
            ForkJoinPool common = ForkJoinPool.commonPool();
            java.util.Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
            int blocked = 0;
            for (java.util.Map.Entry<Thread, StackTraceElement[]> en : all.entrySet()) {
                Thread t = en.getKey();
                // Identidade real: so workers do commonPool (nome de thread e forjavel e
                // factory customizada pode mudar o padrao). Exclui ForkJoinPool-1 etc.
                if (!(t instanceof ForkJoinWorkerThread)) {
                    continue;
                }
                ForkJoinWorkerThread worker = (ForkJoinWorkerThread) t;
                ForkJoinPool workerPool;
                try {
                    workerPool = worker.getPool();
                } catch (Throwable ignored) {
                    continue;
                }
                if (workerPool != common) {
                    continue;
                }
                StackTraceElement[] trace = en.getValue();
                if (trace == null || trace.length == 0) {
                    continue;
                }
                Thread.State state = t.getState();
                boolean parked = state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING
                        || state == Thread.State.BLOCKED;
                // I/O nativo (socket/arquivo) mantem o estado Java em RUNNABLE; o topo da pilha
                // e o metodo nativo bloqueante (ex.: SocketDispatcher.read0, WEPoll.wait).
                boolean nativeIo = state == Thread.State.RUNNABLE && isNativeBlockingIo(trace);
                if (!parked && !nativeIo) {
                    continue;
                }
                if (isIdleStack(trace) || isPoolInternalWait(trace)) {
                    continue;
                }
                // Bloqueio dentro do proprio agente (emitStart etc.) nao e starvation do app.
                if (!nativeIo && isAgentTop(trace)) {
                    continue;
                }
                blocked++;
                if (stacks != null && stacks.size() < MAX_STACKS) {
                    String name;
                    try {
                        name = worker.getName();
                    } catch (Throwable ignored) {
                        name = "worker";
                    }
                    stacks.add(name + "|" + signature(trace));
                }
            }
            return blocked;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * Topo de pilha em metodo nativo bloqueante de E/S (socket, arquivo, canal, poll,
     * seletor). Threads nesses metodos ficam RUNNABLE para a JVM mesmo paradas no
     * kernel; sem isso, um episodio de starvation por I/O nativo nao conta amostras
     * bloqueadas (D-37).
     */
    static boolean isNativeBlockingIo(StackTraceElement[] trace) {
        if (trace == null || trace.length == 0) {
            return false;
        }
        StackTraceElement top = trace[0];
        if (!top.isNativeMethod()) {
            return false;
        }
        String cls = top.getClassName();
        String method = top.getMethodName();
        if (cls == null || method == null) {
            return false;
        }
        // Seletor bloqueado em select(): WEPoll (Windows), EPoll (Linux), KQueue (macOS).
        if ("wait".equals(method) && (cls.endsWith(".WEPoll") || cls.endsWith(".EPoll")
                || cls.endsWith(".KQueue"))) {
            return true;
        }
        boolean ioClass = cls.startsWith("java.net.") || cls.startsWith("sun.nio.ch.")
                || cls.startsWith("java.io.") || cls.startsWith("sun.net.")
                || cls.startsWith("jdk.internal.net.");
        if (!ioClass) {
            return false;
        }
        return method.startsWith("read") || method.startsWith("write")
                || method.startsWith("connect") || method.startsWith("accept")
                || method.startsWith("recv") || method.startsWith("receive")
                || method.startsWith("send") || method.startsWith("poll")
                || method.startsWith("select") || method.startsWith("open")
                || method.startsWith("force") || method.startsWith("transfer")
                || method.startsWith("socketRead") || method.startsWith("socketWrite")
                || method.startsWith("socketConnect") || method.startsWith("socketAccept");
    }

    /**
     * Classificacao do episodio pela evidencia (D-37): BLOCKED_ALL quando a
     * amostragem ja mostra workers bloqueados suficientes (inclui I/O nativo em
     * RUNNABLE); SATURATED quando ha bloqueio parcial sem atingir o limiar.
     * Nao usa {@code getRunningThreadCount() == 0} como prova: no JDK 25+ esse
     * contador retorna 0 mesmo com workers em CPU (JDK-8322732).
     */
    static int sampleKind(boolean nonProductive, boolean blockedEnough) {
        if (!nonProductive) {
            return -1;
        }
        return blockedEnough ? KIND_BLOCKED_ALL : KIND_SATURATED;
    }

    /** Sondagem periodica enquanto ha pool ativo; primeira apos o pool ficar ocioso e imediata. */
    static boolean shouldProbe(boolean suspicious, long nowNanos, long lastProbeNanos,
                               long probeIntervalNanos) {
        if (!suspicious || probeIntervalNanos <= 0L) {
            return false;
        }
        if (lastProbeNanos == NONE) {
            return true;
        }
        return nowNanos - lastProbeNanos >= probeIntervalNanos;
    }

    static void addStacks(java.util.Set<String> target, java.util.Set<String> source) {
        if (target == null || source == null || source.isEmpty()) {
            return;
        }
        for (String s : source) {
            if (target.size() >= MAX_STACKS) {
                break;
            }
            target.add(s);
        }
    }

    static boolean isIdleStack(StackTraceElement[] trace) {
        if (trace == null || trace.length == 0) {
            return false;
        }
        String top = trace[0].getMethodName();
        if (top == null) {
            top = "";
        }
        if (top.contains("sleep")) {
            return false;
        }
        for (int i = 0; i < Math.min(4, trace.length); i++) {
            String method = trace[i].getMethodName();
            if (method != null && method.contains("awaitWork")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Espera interna do pool (ex.: worker criando thread de compensacao em
     * Thread.start0/start chamado por ForkJoinPool/ForkJoinTask): nao e trabalho
     * da aplicacao bloqueado. Se o primeiro frame fora do JDK for da aplicacao,
     * um Thread.start0 legitimo da app nao e excluido.
     */
    static boolean isPoolInternalWait(StackTraceElement[] trace) {
        if (trace == null || trace.length < 2) {
            return false;
        }
        String topCls = trace[0].getClassName();
        String topMethod = trace[0].getMethodName();
        if (!"java.lang.Thread".equals(topCls)
                || !("start".equals(topMethod) || "start0".equals(topMethod))) {
            return false;
        }
        for (int i = 1; i < Math.min(trace.length, 16); i++) {
            String cls = trace[i].getClassName();
            if (cls == null) {
                continue;
            }
            if ("java.lang.Thread".equals(cls) || cls.startsWith("java.lang.ThreadContainer")
                    || cls.startsWith("jdk.internal.")) {
                continue;
            }
            return cls.startsWith("java.util.concurrent.ForkJoin")
                    || cls.startsWith("java.util.concurrent.SharedThreadContainer");
        }
        return false;
    }

    /** Primeiro frame fora do JDK pertence ao agente/bootstrap? */
    private static boolean isAgentTop(StackTraceElement[] trace) {
        for (StackTraceElement f : trace) {
            String cls = f.getClassName();
            if (cls == null) {
                return false;
            }
            if (cls.startsWith("java.") || cls.startsWith("javax.") || cls.startsWith("jdk.")
                    || cls.startsWith("sun.") || cls.startsWith("com.sun.")) {
                continue;
            }
            return cls.startsWith("dev.commonpooldoctor.agent.")
                    || cls.startsWith("dev.commonpooldoctor.bootstrap.");
        }
        return false;
    }

    /** Top frames significativos: pula infraestrutura do pool e do agente; trunca em MAX_STACK_CHARS. */
    private static String signature(StackTraceElement[] trace) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (StackTraceElement f : trace) {
            String cls = f.getClassName();
            if (cls == null) {
                continue;
            }
            if (cls.startsWith("java.util.concurrent.ForkJoinPool")
                    || cls.startsWith("java.util.concurrent.ForkJoinWorkerThread")
                    || cls.startsWith("java.util.concurrent.ForkJoinTask")
                    || cls.startsWith("dev.commonpooldoctor.agent.")
                    || cls.startsWith("dev.commonpooldoctor.bootstrap.")) {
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

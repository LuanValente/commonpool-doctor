
package dev.commonpooldoctor.cli;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Analise de um dump JFR para o relatorio texto (M1, CLI-1).
 *
 * Join temporal exato do doc 06 secao 3: para cada evento de bloqueio dos
 * 8 tipos do JDK com duracao maior ou igual ao threshold efetivo, candidatos
 * sao CpDTaskExec da mesma thread com o inicio do bloqueio dentro do
 * intervalo da tarefa (tol. 10 ms); vence o mais interno (maior startMs,
 * empate -> menor duracao, empate -> taskClass).
 *
 * Atribuicao em camadas (cada bloco recebe exatamente um nivel):
 * 1) context: tarefa com snapshot (request/endpoint) -> endpoint e request, confianca alta;
 * 2) task: tarefa sem snapshot -> endpoint "<sem-contexto>" + tarefa (thread + intervalo)
 *    + top frame da pilha do evento de bloqueio, confianca media; nao conta em requests;
 * 3) none: sem tarefa -> unattributed.outside-task, confianca nenhuma.
 * Tempo total e thread-time (soma das duracoes).
 */
final class Report {
    private Report() {
    }

    static final class Options {
        int top = 5;
        boolean noStacks;
        boolean explain;
        boolean requests;
        long blockThresholdMs = 10L;
        boolean blockThresholdSet;
        long minBlockedMs = 0L;
        int maxStackFrames = 12;
        String poolScope;
        String endpointFilter;
        String output;
        boolean invalid;
        String format = "text";
        boolean allowStarvation;
        StringBuilder outputText = new StringBuilder();
        java.util.List<String> failOverRules = new java.util.ArrayList<>();
    }

    static final class Result {
        final String text;
        final int exitCode;
        final Analysis analysis;

        Result(String text, int exitCode) {
            this.text = text;
            this.exitCode = exitCode;
            this.analysis = null;
        }

        Result(String text, int exitCode, Analysis analysis) {
            this.text = text;
            this.exitCode = exitCode;
            this.analysis = analysis;
        }
    }

    /** Dados estruturados da análise (texto, JSON e gate consomem o mesmo objeto). */
    static final class Analysis {
        List<Path> files;
        Options opts;
        AgentInfo info;
        List<Task> tasks;
        Map<String, EndpointAgg> endpoints;
        Map<String, RequestAgg> requests;
        List<Block> unattributed;
        Map<String, Long> unattributedReasons;
        Map<String, Long> discarded;
        long attributedEvents;
        long attributedNanos;
        long taskEvents;
        long taskNanos;
        long agentInternalEvents;
        long agentInternalNanos;
        long agentInternalIdleEvents;
        long agentInternalIdleNanos;
        long agentInternalContentionEvents;
        long agentInternalContentionNanos;
        long unattributedNanos;
        long recordingStartMs;
        long recordingEndMs;
        long inScopeEvents;
        long inScopeNanos;
        Map<String, Long> discardedNanos;
        long thresholdMs;
        long minMs;
        String poolScope;
        List<StarvationEpisode> episodes;
        int partialTasks;
        long noRequestContextEvents;
        long noRequestContextNanos;
        String requestContext = "none";
    }

    static final class StarvationEpisode {
        long startMs;
        long durationMs;
        int kind;
        int peakQueued;
        int parallelism;
        int poolSize;
        int activeAtPeak;
        int runningAtPeak;
        long stealDelta;
        boolean partial;
        /** Evento com contadores impossiveis (negativos ou blockedSamples > samples): normalizado, nunca confirma. */
        boolean malformed;
        /** Confirmado pelo sampler (amostras sustentadas) ou, sem amostras, por eventos JFR reais sobrepostos. */
        boolean confirmed;
        /** Workers distintos com evento de bloqueio JFR real (nao ocioso) sobreposto ao episodio. */
        int blockedWorkers;
        /** Minimo de workers bloqueados exigido para confirmar: max(1, min(p-1, ceil(2p/3))) para p >= 2. */
        int requiredBlockedWorkers;
        /** Razao entre workers bloqueados efetivos (pico do sampler quando fonte sampler; senao blockedWorkers) e parallelism. */
        double blockedRatio;
        /** Total de amostras do episodio no sampler (0 = agente antigo/sem amostras). */
        int samples;
        /** Amostras em que >= required workers distintos estavam bloqueados. */
        int blockedSamples;
        /** Pico de workers distintos do commonPool bloqueados (nao ociosos) numa amostra. */
        int blockedThreadCount;
        /** Pico de workers distintos SIMULTANEAMENTE bloqueados por eventos JFR reais (calculado pelo CLI). */
        int jfrSimultaneousWorkers;
        /** Maior trecho continuo (ms) com >= requiredBlockedWorkers simultaneamente bloqueados por eventos JFR reais. */
        long jfrSimultaneousMs;
        /** Assinaturas de pilha capturadas pelo sampler (linhas worker|frames). */
        String blockedStacks;
        /** Fonte da confirmacao: "sampler", "jfr-overlap", "jfr-simultaneous" ou "none". */
        String confirmationSource = "none";
        /** Contexto de request nos bloqueios sobrepostos: "present" ou "none". */
        String requestContext = "none";

        /** Workers bloqueados efetivos para exibicao/gate: pico do sampler na fonte sampler; senao JFR real. */
        int effectiveBlockedWorkers() {
            return "sampler".equals(confirmationSource) ? blockedThreadCount : blockedWorkers;
        }

        double effectiveBlockedRatio(int parallelism) {
            return parallelism > 0 ? (double) effectiveBlockedWorkers() / (double) parallelism : 0.0;
        }
    }

    private static final Set<String> BLOCK_EVENTS = Set.of(
            "jdk.ThreadPark", "jdk.JavaMonitorEnter", "jdk.JavaMonitorWait", "jdk.ThreadSleep",
            "jdk.SocketRead", "jdk.SocketWrite", "jdk.FileRead", "jdk.FileWrite");

    private static final String TASK_EVENT = "dev.commonpooldoctor.CpDTaskExec";
    private static final String TASK_START_EVENT = "dev.commonpooldoctor.CpDTaskStart";
    private static final String INFO_EVENT = "dev.commonpooldoctor.CpDAgentInfo";
    private static final String STARVATION_EVENT = "dev.commonpooldoctor.CpDStarvation";

    /** Endpoint sintetico do nivel 2: tarefa casada, snapshot vazio. Nunca inventa endpoint real. */
    static final String NO_CONTEXT_ENDPOINT = "<sem-contexto>";
    static final String CONFIDENCE_CONTEXT = "context";
    static final String CONFIDENCE_TASK = "task";
    static final String CONFIDENCE_NONE = "none";

    /** Frames do proprio agente (instrumentacao/emissao): overhead da ferramenta, nao da aplicacao. */
    private static final String AGENT_PKG = "dev.commonpooldoctor.agent.";
    private static final String BOOTSTRAP_PKG = "dev.commonpooldoctor.bootstrap.";

    /** Primeiro frame fora de java.* / jdk.* / agente.* da pilha do evento de bloqueio (fato do dump). */
    static final class TopFrame {
        String className;
        String method;
        String file;
        int line = -1;
    }

    /** CpDTaskStart lido do JFR: inicio de tarefa, pareado com CpDTaskExec pelo inicio. */
    static final class TaskStart {
        long threadId;
        String threadName;
        String taskClass;
        int poolKind;
        long startMs;
        long jfrStartNanos;
        String requestId;
        String traceId;
        String spanId;
        String endpoint;
    }

    static final class Task {
        long threadId;
        String threadName;
        String taskClass;
        int poolKind;
        long startMs;
        long endMs;
        long startNanos;
        long endNanos;
        long jfrStartNanos;
        long jfrEndNanos;
        long durationNanos;
        String requestId;
        String traceId;
        String spanId;
        String endpoint;
        boolean sample;
        /** Tarefa em andamento no fim da gravacao (CpDTaskStart sem CpDTaskExec correspondente). */
        boolean partial;

        boolean hasSnapshot() {
            return requestId != null || traceId != null || spanId != null || endpoint != null;
        }

        String endpointKey() {
            return endpoint != null ? endpoint : "<unknown>";
        }

        String requestKey() {
            return requestId != null ? requestId : "<unknown>";
        }
    }

    private static final class Block {
        long threadId;
        String threadName;
        String kind;
        long startMs;
        long endMs;
        long startNanos;
        long endNanos;
        long durationNanos;
        List<String> frames = List.of();
        String signature = "<sem stack>";
        TopFrame topFrame;
        /** 2o frame da aplicacao no mesmo stack ("chamado por"). */
        TopFrame callerFrame;
        /** true quando o primeiro frame nao-JDK da pilha e do proprio agente (bucket AGENT-INTERNAL). */
        boolean agentInternal;
        /** true quando o bucket interno e sleep periodico do proprio agente (sleepQuietly/dumpLoop). */
        boolean agentInternalIdle;
        /** Primeiro frame real da pilha, inclusive JDK, pulando apenas frames do agente. */
        String primitiveFrame;
        /** Worker ocioso (awaitWork nos 4 primeiros frames), lido da pilha bruta. */
        boolean idleWait;
        /** Bloco sintetizado a partir das amostras do sampler (sleep em andamento sem evento JFR). */
        boolean syntheticSampler;
        String kindLabel() {
            if (!syntheticSampler) {
                return labelOf(kind);
            }
            String base = labelOf(kind);
            return "sampler".equals(base) ? "sampler" : base + " (sampler)";
        }

        long durationMs() {
            return durationNanos / 1_000_000L;
        }

        /** Worker do commonPool estrito: ForkJoinPool.commonPool-worker-<n>. */
        boolean commonWorkerThread() {
            return isCommonWorkerName(threadName);
        }

        /** Worker de qualquer ForkJoinPool (common ou customizado, ex. ForkJoinPool-1-worker-1). */
        boolean isForkJoinWorkerThread() {
            return isForkJoinWorkerName(threadName);
        }

        /** Worker ocioso aguardando trabalho (awaitWork/runWorker): nao e bloqueio de aplicacao. */
        boolean isIdleWait() {
            return idleWait;
        }
    }

    private static final class AgentInfo {
        String version;
        String mode;
        String jdk;
        String propagate;
        long blockThresholdMs;
        long taskMinDurationMs;
        String taskEventMode;
        String poolScope;
        int parallelism;
        int poolSize;
        boolean starvation;
        String jfrFile;
        String jfrMaxSize;
        String jfrMaxAge;
        String detectMode;
    }

    static final class EndpointAgg {
        String endpoint;
        long events;
        long blockedNanos;
        List<Long> eventMs = new ArrayList<>();
        Map<String, Long> perRequestNanos = new TreeMap<>();
        Map<String, StackAgg> stacks = new HashMap<>();
        String confidence = CONFIDENCE_CONTEXT;
        String taskThread;
        long taskStartEpochMs;
        long taskEndEpochMs;
        String topKind;
        TopFrame topFrame;
        TopFrame callerFrame;
        String primitiveFrame;
        Map<String, TaskGroup> taskGroups = new HashMap<>();

        /** Tarefa dominante do grupo <sem-contexto> (maior thread-time bloqueado). */
        void pickDominantTask() {
            TaskGroup best = null;
            for (TaskGroup g : taskGroups.values()) {
                if (best == null || g.nanos > best.nanos) {
                    best = g;
                }
            }
            if (best != null) {
                taskThread = best.threadName;
                taskStartEpochMs = best.startMs;
                taskEndEpochMs = best.endMs;
                topKind = best.kindLabel;
                topFrame = best.topFrame;
            }
            StackAgg dominantStack = null;
            for (StackAgg s : stacks.values()) {
                if (dominantStack == null || s.blockedNanos > dominantStack.blockedNanos) {
                    dominantStack = s;
                }
            }
            if (dominantStack != null) {
                topKind = dominantStack.kindLabel;
                topFrame = dominantStack.topFrame;
                callerFrame = dominantStack.callerFrame;
                primitiveFrame = dominantStack.primitiveFrame;
            }
        }
    }

    private static final class TaskGroup {
        String threadName;
        long startMs;
        long endMs;
        long nanos;
        String kindLabel;
        TopFrame topFrame;
    }

    static final class StackAgg {
        String signature;
        List<String> frames;
        long count;
        long blockedNanos;
        String confidence = CONFIDENCE_CONTEXT;
        String taskThread;
        long taskStartEpochMs;
        String kindLabel;
        TopFrame topFrame;
        TopFrame callerFrame;
        String primitiveFrame;
    }

    static final class RequestAgg {
        String requestId;
        String traceId;
        String endpoint;
        long blockedNanos;
        long events;
        String firstStack = "";
    }

    static Result analyze(List<Path> files, Options opts) throws IOException {
        List<Task> tasks = new ArrayList<>();
        List<TaskStart> taskStarts = new ArrayList<>();
        List<Block> blocks = new ArrayList<>();
        List<StarvationEpisode> rawEpisodes = new ArrayList<>();
        AgentInfo info = null;
        boolean anyEvent = false;
        boolean anyCpd = false;
        long recordingStartMs = Long.MAX_VALUE;
        long recordingEndMs = Long.MIN_VALUE;
        long recordingEndNanos = Long.MIN_VALUE;
        try {
            for (Path file : files) {
                RecordingFile recording = new RecordingFile(file);
                try (recording) {
                while (recording.hasMoreEvents()) {
                    RecordedEvent event = recording.readEvent();
                    anyEvent = true;
                    try {
                        java.time.Instant evStartInstant = event.getStartTime();
                        java.time.Instant evEndInstant = event.getEndTime();
                        long evStart = evStartInstant.toEpochMilli();
                        long evEnd = evEndInstant.toEpochMilli();
                        if (evStart < recordingStartMs) recordingStartMs = evStart;
                        if (evEnd > recordingEndMs) recordingEndMs = evEnd;
                        long evEndNs = evEndInstant.getEpochSecond() * 1_000_000_000L + evEndInstant.getNano();
                        if (evEndNs > recordingEndNanos) recordingEndNanos = evEndNs;
                    } catch (RuntimeException ignored) {
                        // evento sem timestamp legivel: ignora para a janela
                    }
                    String name = event.getEventType().getName();
                    if (TASK_EVENT.equals(name)) {
                        anyCpd = true;
                        tasks.add(readTask(event));
                    } else if (TASK_START_EVENT.equals(name)) {
                        anyCpd = true;
                        taskStarts.add(readTaskStart(event));
                    } else if (INFO_EVENT.equals(name)) {
                        anyCpd = true;
                        AgentInfo next = readInfo(event);
                        if (info == null) {
                            info = next;
                        } else {
                            if (next.parallelism > info.parallelism) info.parallelism = next.parallelism;
                            if (next.poolSize > info.poolSize) info.poolSize = next.poolSize;
                            if (next.version != null) info.version = next.version;
                            if (next.mode != null) info.mode = next.mode;
                            if (next.jdk != null) info.jdk = next.jdk;
                        }
                    } else if (STARVATION_EVENT.equals(name)) {
                        anyCpd = true;
                        rawEpisodes.add(readStarvation(event));
                    } else if (name.startsWith("dev.commonpooldoctor.CpD")) {
                        anyCpd = true;
                    } else if (BLOCK_EVENTS.contains(name)) {
                        blocks.add(readBlock(event, name));
                    }
                }
                }
            }
        } catch (RuntimeException | IOException e) {
            return new Result("", 3);
        }
        if (!anyEvent) {
            return new Result("", 3);
        }
        if (!anyCpd) {
            return new Result("", 4);
        }

        long thresholdMs = opts.blockThresholdSet ? opts.blockThresholdMs
                : (info != null ? info.blockThresholdMs : opts.blockThresholdMs);
        long minMs = Math.max(thresholdMs, opts.minBlockedMs);
        String poolScope = opts.poolScope != null ? opts.poolScope
                : (info != null && info.poolScope != null ? info.poolScope : "common");
        long recEndMs = recordingEndMs == Long.MIN_VALUE ? 0L : recordingEndMs;
        long recEndNanos = recordingEndNanos == Long.MIN_VALUE ? recEndMs * 1_000_000L : recordingEndNanos;
        addPartialTasks(tasks, taskStarts, recEndMs, recEndNanos);

        Map<String, Long> discarded = new TreeMap<>();
        Map<String, Long> discardedNanos = new TreeMap<>();
        for (String bucket : List.of("below-threshold", "pool-out-of-scope", "outside-task",
                "no-snapshot", "non-worker-thread", "idle-worker", "endpoint-filtered")) {
            discarded.put(bucket, 0L);
            discardedNanos.put(bucket, 0L);
        }
        long inScopeEvents = 0L;
        long inScopeNanos = 0L;

        tasks.sort(Comparator.comparingLong((Task t) -> t.threadId)
                .thenComparingLong(t -> t.startMs)
                .thenComparingLong(t -> t.durationNanos)
                .thenComparing(t -> t.taskClass == null ? "" : t.taskClass));
        blocks.sort(Comparator.comparingLong((Block b) -> b.threadId)
                .thenComparingLong(b -> b.startMs)
                .thenComparingLong(b -> b.endMs));

        // Episodios: parciais do mesmo inicio viram um so. A confirmacao olha SOMENTE
        // eventos JFR reais (nunca sinteticos); blocos sinteticos do sampler entram
        // depois, apenas para episodios confirmados pela fonte sampler.
        List<StarvationEpisode> episodes = mergeEpisodes(rawEpisodes);
        List<Block> realBlocks = new ArrayList<>(blocks);
        confirmEpisodes(episodes, realBlocks, info, tasks);
        addSyntheticSamplerBlocks(episodes, tasks, realBlocks, blocks);
        blocks.sort(Comparator.comparingLong((Block b) -> b.threadId)
                .thenComparingLong(b -> b.startMs)
                .thenComparingLong(b -> b.endMs));

        Map<Long, List<Task>> byThread = new HashMap<>();
        for (Task t : tasks) {
            byThread.computeIfAbsent(t.threadId, k -> new ArrayList<>()).add(t);
        }

        Map<String, EndpointAgg> endpoints = new TreeMap<>();
        Map<String, RequestAgg> requests = new TreeMap<>();
        List<Block> unattributed = new ArrayList<>();
        Map<String, Long> unattributedReasons = new TreeMap<>();
        long attributedEvents = 0L;
        long attributedNanos = 0L;
        long taskEvents = 0L;
        long taskNanos = 0L;
        long agentInternalEvents = 0L;
        long agentInternalNanos = 0L;
        long agentInternalIdleEvents = 0L;
        long agentInternalIdleNanos = 0L;
        long agentInternalContentionEvents = 0L;
        long agentInternalContentionNanos = 0L;

        for (Block block : blocks) {
            if (block.agentInternal) {
                // Overhead da ferramenta (qualquer bloqueio em thread do proprio agente: sleep do
                // StarvationSampler, sleep do thread de dump periodico, contencao no
                // TaskListenerImpl.emit ao emitir CpDTaskExec):
                // nao e bloqueio da aplicacao. Fica FORA de endpoints, requests e do gate,
                // mas e sempre contado no RESUMO e no JSON (nunca descartado em silencio).
                agentInternalEvents++;
                agentInternalNanos += block.durationNanos;
                if (block.agentInternalIdle) {
                    agentInternalIdleEvents++;
                    agentInternalIdleNanos += block.durationNanos;
                } else {
                    agentInternalContentionEvents++;
                    agentInternalContentionNanos += block.durationNanos;
                }
                continue;
            }
            // D-34: escopo do bloco decidido antes da atribuicao. Nao-worker (Tomcat,
            // Hikari, JGit, main etc.) fica SOMENTE em discarded["non-worker-thread"];
            // nunca vira unattributed, atribuido ou inScopeBlockEvents.
            if (!block.isForkJoinWorkerThread()) {
                discarded.merge("non-worker-thread", 1L, Long::sum);
                discardedNanos.merge("non-worker-thread", block.durationNanos, Long::sum);
                continue;
            }
            // Worker de ForkJoinPool customizado com poolScope=common fica fora do escopo.
            if (!block.commonWorkerThread() && !"all".equals(poolScope)) {
                discarded.merge("pool-out-of-scope", 1L, Long::sum);
                discardedNanos.merge("pool-out-of-scope", block.durationNanos, Long::sum);
                continue;
            }
            // Worker ocioso (awaitWork) e descarte de escopo proprio, nunca non-worker-thread.
            if (block.isIdleWait()) {
                inScopeEvents++;
                inScopeNanos += block.durationNanos;
                discarded.merge("idle-worker", 1L, Long::sum);
                discardedNanos.merge("idle-worker", block.durationNanos, Long::sum);
                continue;
            }
            if (block.durationMs() < minMs) {
                inScopeEvents++;
                inScopeNanos += block.durationNanos;
                discarded.merge("below-threshold", 1L, Long::sum);
                discardedNanos.merge("below-threshold", block.durationNanos, Long::sum);
                continue;
            }
            List<Task> threadTasks = byThread.getOrDefault(block.threadId, List.of());
            Task best = null;
            Task bestAnyPool = null;
            for (Task t : threadTasks) {
                // B1: sob concorrencia o fim do bloqueio JFR ultrapassa o fim da tarefa
                // em ate dezenas de ms (despertar escalonado). Aceita inicio dentro da
                // tarefa (tolerancia 5 ms) com tolerancia de fim escalonada:
                // max(5 ms, 25% da duracao do bloco). O desempate innermost continua valendo.
                long blockDurNanos = Math.max(0L, block.endNanos - block.startNanos);
                // Rodada 3 (raiz): o INICIO do bloqueio dentro da tarefa basta.
                // O fim JFR do bloco ultrapassa o fim registrado da tarefa em ate
                // ~37 ms sob concorrencia (despertar escalonado + truncamento de
                // currentTimeMillis); exigir cobertura do fim zerava a atribuicao.
                // Reconstruir pelo fim JFR do CpDTaskExec tambem falha: o evento e
                // cometido apos o exit, deslocando o inicio 15-37 ms. Logo: inicio
                // dentro de [inicioTol, fimTol] no relogio de parede. O desempate
                // innermost continua escolhendo a tarefa mais interna.
                boolean startsInside = block.startMs >= t.startMs - 10L && block.startMs <= t.endMs + 10L;
                boolean covers = startsInside;
                if (covers) {
                    if (better(t, bestAnyPool)) {
                        bestAnyPool = t;
                    }
                    if (!inScope(t.poolKind, poolScope)) {
                        continue;
                    }
                    if (better(t, best)) {
                        best = t;
                    }
                }
            }
            if (best == null) {
                if (bestAnyPool != null) {
                    discarded.merge("pool-out-of-scope", 1L, Long::sum);
                    discardedNanos.merge("pool-out-of-scope", block.durationNanos, Long::sum);
                    continue;
                }
                inScopeEvents++;
                inScopeNanos += block.durationNanos;
                unattributed.add(block);
                unattributedReasons.merge("outside-task", 1L, Long::sum);
                discarded.merge("outside-task", 1L, Long::sum);
                discardedNanos.merge("outside-task", block.durationNanos, Long::sum);
                continue;
            }
            // Nivel 1 (context) x nivel 2 (task): a tarefa existe nos dois; o snapshot decide.
            // Nivel 3 (none) ja foi tratado acima (best == null -> outside-task).
            final boolean hasContext = best.hasSnapshot();
            final String endpoint = hasContext ? best.endpointKey() : NO_CONTEXT_ENDPOINT;
            if (opts.endpointFilter != null
                    && !endpoint.toLowerCase(Locale.ROOT).contains(opts.endpointFilter.toLowerCase(Locale.ROOT))) {
                inScopeEvents++;
                inScopeNanos += block.durationNanos;
                discarded.merge("endpoint-filtered", 1L, Long::sum);
                discardedNanos.merge("endpoint-filtered", block.durationNanos, Long::sum);
                continue;
            }
            inScopeEvents++;
            inScopeNanos += block.durationNanos;
            if (hasContext) {
                attributedEvents++;
                attributedNanos += block.durationNanos;
            } else {
                taskEvents++;
                taskNanos += block.durationNanos;
            }
            final TopFrame blockTopFrame = block.topFrame;
            final String blockKindLabel = block.kindLabel();
            EndpointAgg agg = endpoints.computeIfAbsent(endpoint, k -> {
                EndpointAgg a = new EndpointAgg();
                a.endpoint = endpoint;
                a.confidence = hasContext ? CONFIDENCE_CONTEXT : CONFIDENCE_TASK;
                return a;
            });
            agg.events++;
            agg.blockedNanos += block.durationNanos;
            agg.eventMs.add(block.durationMs());
            final Task blockTask = best;
            if (!hasContext) {
                String groupKey = blockTask.threadName + "@" + blockTask.startMs;
                TaskGroup group = agg.taskGroups.computeIfAbsent(groupKey, k -> {
                    TaskGroup g = new TaskGroup();
                    g.threadName = blockTask.threadName;
                    g.startMs = blockTask.startMs;
                    g.endMs = blockTask.endMs;
                    g.kindLabel = blockKindLabel;
                    return g;
                });
                group.nanos += block.durationNanos;
                if (group.topFrame == null) {
                    group.topFrame = blockTopFrame;
                }
            }
            // Nivel 2 agrupa por assinatura de bloqueio (topFrame), nao pela pilha inteira.
            final String stackKey = hasContext ? block.signature : signatureOf(blockTopFrame);
            final TopFrame blockCallerFrame = block.callerFrame;
            final String blockPrimitiveFrame = block.primitiveFrame;
            StackAgg stack = agg.stacks.computeIfAbsent(stackKey, k -> {
                StackAgg s = new StackAgg();
                s.signature = stackKey;
                s.frames = block.frames;
                s.primitiveFrame = blockPrimitiveFrame;
                s.confidence = hasContext ? CONFIDENCE_CONTEXT : CONFIDENCE_TASK;
                if (!hasContext) {
                    s.taskThread = blockTask.threadName;
                    s.taskStartEpochMs = blockTask.startMs;
                    s.kindLabel = blockKindLabel;
                    s.topFrame = blockTopFrame;
                    s.callerFrame = blockCallerFrame;
                }
                return s;
            });
            if (!hasContext && stack.callerFrame == null && blockCallerFrame != null) {
                stack.callerFrame = blockCallerFrame;
            }
            stack.count++;
            stack.blockedNanos += block.durationNanos;

            if (!hasContext) {
                // Nivel 2 nao tem request nem endpoint real: fora de requestsAffected e das metricas por request.
                continue;
            }
            agg.perRequestNanos.merge(blockTask.requestKey(), block.durationNanos, Long::sum);

            final Task attributedTask = best;
            final String attributedEndpoint = endpoint;
            RequestAgg req = requests.computeIfAbsent(attributedTask.requestKey(), k -> {
                RequestAgg r = new RequestAgg();
                r.requestId = attributedTask.requestKey();
                r.traceId = attributedTask.traceId;
                r.endpoint = attributedEndpoint;
                return r;
            });
            req.blockedNanos += block.durationNanos;
            req.events++;
            if (req.firstStack.isEmpty()) {
                req.firstStack = block.signature;
            }
        }

        for (EndpointAgg agg : endpoints.values()) {
            agg.pickDominantTask();
        }
        long unattributedNanosTotal = 0L;
        for (Block b : unattributed) { unattributedNanosTotal += b.durationNanos; }
        // requestContext e recalculado com os blocos finais (reais + sinteticos de episodios confirmados).
        for (StarvationEpisode ep : episodes) {
            ep.requestContext = episodeHasRequestContext(ep, blocks, tasks) ? "present" : "none";
        }
        Analysis analysis = new Analysis();
        analysis.files = files; analysis.opts = opts; analysis.info = info; analysis.tasks = tasks;
        analysis.endpoints = endpoints; analysis.requests = requests;
        analysis.unattributed = unattributed; analysis.unattributedReasons = unattributedReasons;
        analysis.discarded = discarded; analysis.attributedEvents = attributedEvents;
        analysis.attributedNanos = attributedNanos;
        analysis.taskEvents = taskEvents; analysis.taskNanos = taskNanos;
        analysis.agentInternalEvents = agentInternalEvents; analysis.agentInternalNanos = agentInternalNanos;
        analysis.agentInternalIdleEvents = agentInternalIdleEvents; analysis.agentInternalIdleNanos = agentInternalIdleNanos;
        analysis.agentInternalContentionEvents = agentInternalContentionEvents;
        analysis.agentInternalContentionNanos = agentInternalContentionNanos;
        analysis.unattributedNanos = unattributedNanosTotal;
        analysis.recordingStartMs = recordingStartMs == Long.MAX_VALUE ? 0L : recordingStartMs;
        analysis.recordingEndMs = recordingEndMs == Long.MIN_VALUE ? 0L : recordingEndMs;
        analysis.inScopeEvents = inScopeEvents;
        analysis.inScopeNanos = inScopeNanos;
        analysis.discardedNanos = discardedNanos;
        analysis.thresholdMs = thresholdMs; analysis.minMs = minMs; analysis.poolScope = poolScope;
        analysis.episodes = episodes;
        int partialCount = 0;
        for (Task t : tasks) {
            if (t.partial) partialCount++;
        }
        analysis.partialTasks = partialCount;
        analysis.noRequestContextEvents = taskEvents;
        analysis.noRequestContextNanos = taskNanos;
        analysis.requestContext = attributedEvents > 0L ? "present" : "none";
        String text = "json".equals(opts.format)
                ? renderJson(analysis)
                : render(files, opts, info, tasks, endpoints, requests, unattributed,
                        unattributedReasons, discarded, attributedEvents, attributedNanos,
                        taskEvents, taskNanos, agentInternalEvents, agentInternalNanos,
                        agentInternalIdleEvents, agentInternalIdleNanos,
                        agentInternalContentionEvents, agentInternalContentionNanos,
                        unattributed.size(), thresholdMs, minMs, poolScope, episodes,
                        analysis.recordingStartMs, analysis.recordingEndMs, inScopeEvents, inScopeNanos,
                        !taskStarts.isEmpty());
        return new Result(text, 0, analysis);
    }

    private static boolean better(Task candidate, Task current) {
        if (current == null) {
            return true;
        }
        long candStart = candidate.jfrStartNanos != 0L ? candidate.jfrStartNanos : candidate.startNanos;
        long curStart = current.jfrStartNanos != 0L ? current.jfrStartNanos : current.startNanos;
        if (candStart != curStart) {
            return candStart > curStart;
        }
        if (candidate.durationNanos != current.durationNanos) {
            return candidate.durationNanos < current.durationNanos;
        }
        String a = candidate.taskClass == null ? "" : candidate.taskClass;
        String b = current.taskClass == null ? "" : current.taskClass;
        return a.compareTo(b) < 0;
    }

    private static boolean inScope(int poolKind, String poolScope) {
        if (poolKind == 0) {
            return true;
        }
        return poolKind == 1 && "all".equals(poolScope);
    }

    private static Task readTask(RecordedEvent event) {
        Task t = new Task();
        try {
            t.threadId = event.getThread() != null ? event.getThread().getJavaThreadId() : -1L;
            t.threadName = event.getThread() != null ? event.getThread().getJavaName() : null;
        } catch (RuntimeException ignored) {
        }
        t.taskClass = safeString(event, "taskClass");
        t.poolKind = safeInt(event, "poolKind");
        t.startMs = safeLong(event, "startEpochMillis");
        t.durationNanos = safeLong(event, "durationNanos");
        t.endMs = t.startMs + t.durationNanos / 1_000_000L;
        t.startNanos = t.startMs * 1_000_000L;
        try {
            // Rodada 3 (raiz): CpDTaskExec e cometido no fim da tarefa; o fim JFR
            // do evento menos durationNanos reconstroi o inicio no MESMO relogio
            // dos eventos de bloqueio (JFR), eliminando o truncamento de
            // currentTimeMillis que gerava overrun de ate 37 ms sob concorrencia.
            java.time.Instant taskEnd = event.getEndTime();
            long endNs = taskEnd.getEpochSecond() * 1_000_000_000L + taskEnd.getNano();
            t.jfrStartNanos = endNs - t.durationNanos;
            t.jfrEndNanos = endNs;
        } catch (RuntimeException ignored) {
            t.jfrStartNanos = t.startNanos;
            t.jfrEndNanos = t.endNanos;
        }
        t.endNanos = t.startNanos + t.durationNanos;
        if (t.jfrEndNanos == 0L) {
            t.jfrEndNanos = t.endNanos;
        }
        t.requestId = safeString(event, "requestId");
        t.traceId = safeString(event, "traceId");
        t.spanId = safeString(event, "spanId");
        t.endpoint = safeString(event, "endpoint");
        t.sample = safeBoolean(event, "sample");
        return t;
    }

    private static TaskStart readTaskStart(RecordedEvent event) {
        TaskStart s = new TaskStart();
        try {
            s.threadId = event.getThread() != null ? event.getThread().getJavaThreadId() : -1L;
            s.threadName = event.getThread() != null ? event.getThread().getJavaName() : null;
        } catch (RuntimeException ignored) {
        }
        s.taskClass = safeString(event, "taskClass");
        s.poolKind = safeInt(event, "poolKind");
        s.startMs = safeLong(event, "startEpochMillis");
        try {
            java.time.Instant st = event.getStartTime();
            s.jfrStartNanos = st.getEpochSecond() * 1_000_000_000L + st.getNano();
        } catch (RuntimeException ignored) {
            s.jfrStartNanos = s.startMs * 1_000_000L;
        }
        s.requestId = safeString(event, "requestId");
        s.traceId = safeString(event, "traceId");
        s.spanId = safeString(event, "spanId");
        s.endpoint = safeString(event, "endpoint");
        return s;
    }

    /**
     * Pareia CpDTaskStart com CpDTaskExec por (threadId, startEpochMillis). Start sem exec
     * correspondente e tarefa ainda em andamento (parcial=true) que termina no fim da gravacao.
     */
    private static void addPartialTasks(List<Task> tasks, List<TaskStart> starts,
            long recordingEndMs, long recordingEndNanos) {
        if (starts == null || starts.isEmpty()) {
            return;
        }
        Map<String, Integer> execCount = new HashMap<>();
        for (Task t : tasks) {
            Integer cur = execCount.get(t.threadId + "@" + t.startMs);
            execCount.put(t.threadId + "@" + t.startMs, cur == null ? 1 : cur + 1);
        }
        for (TaskStart s : starts) {
            String key = s.threadId + "@" + s.startMs;
            Integer available = execCount.get(key);
            if (available != null && available > 0) {
                execCount.put(key, available - 1);
                continue;
            }
            Task t = new Task();
            t.threadId = s.threadId;
            t.threadName = s.threadName;
            t.taskClass = s.taskClass;
            t.poolKind = s.poolKind;
            t.startMs = s.startMs;
            t.endMs = Math.max(s.startMs, recordingEndMs);
            t.startNanos = s.startMs * 1_000_000L;
            t.jfrStartNanos = s.jfrStartNanos;
            long jfrEnd = Math.max(s.jfrStartNanos, recordingEndNanos);
            t.jfrEndNanos = jfrEnd;
            t.durationNanos = Math.max(0L, jfrEnd - s.jfrStartNanos);
            t.endNanos = t.startNanos + t.durationNanos;
            t.requestId = s.requestId;
            t.traceId = s.traceId;
            t.spanId = s.spanId;
            t.endpoint = s.endpoint;
            t.sample = false;
            t.partial = true;
            tasks.add(t);
        }
    }

    /**
     * Blocos sinteticos a partir das assinaturas de pilha do sampler: cobrem sleeps/esperas
     * em andamento que nunca geraram evento JFR (processo morto no meio). So sintetiza para
     * episodio CONFIRMADO com fonte sampler (candidato nunca vira bloco) e worker com tarefa
     * parcial sobreposta e sem NENHUM bloco JFR real nao ocioso sobreposto ao episodio.
     */
    private static void addSyntheticSamplerBlocks(List<StarvationEpisode> episodes, List<Task> tasks,
            List<Block> realBlocks, List<Block> out) {
        if (episodes == null || episodes.isEmpty()) {
            return;
        }
        for (StarvationEpisode ep : episodes) {
            if (!ep.confirmed || !"sampler".equals(ep.confirmationSource)) {
                continue;
            }
            if (ep.blockedStacks == null || ep.blockedStacks.isEmpty()) {
                continue;
            }
            long epStart = ep.startMs;
            long epEnd = ep.startMs + Math.max(0L, ep.durationMs);
            Map<String, String> workerSig = new java.util.LinkedHashMap<>();
            for (String line : ep.blockedStacks.split("\\n")) {
                if (line == null) {
                    continue;
                }
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                int bar = line.indexOf('|');
                if (bar <= 0 || bar + 1 >= line.length()) {
                    continue;
                }
                String worker = line.substring(0, bar).trim();
                String sig = line.substring(bar + 1).trim();
                workerSig.putIfAbsent(worker, sig);
            }
            for (Map.Entry<String, String> en : workerSig.entrySet()) {
                String worker = en.getKey();
                String sig = en.getValue();
                Task partial = null;
                for (Task t : tasks) {
                    if (!t.partial || t.threadName == null || !t.threadName.equals(worker)) {
                        continue;
                    }
                    if (t.endMs < epStart || t.startMs > epEnd) {
                        continue;
                    }
                    if (partial == null || t.startMs > partial.startMs) {
                        partial = t;
                    }
                }
                if (partial == null) {
                    continue;
                }
                if (hasRealBlock(realBlocks, worker, epStart, epEnd)) {
                    continue;
                }
                long s = Math.max(epStart, partial.startMs);
                long e = Math.min(epEnd, Math.max(partial.endMs, s));
                if (e <= s) {
                    continue;
                }
                List<TopFrame> parsed = parseSigEntries(sig);
                List<String> frames = new ArrayList<>();
                List<TopFrame> app = new ArrayList<>();
                for (TopFrame tf : parsed) {
                    frames.add(topFrameText(tf));
                    if (app.size() < 2 && !isJdkFrame(tf.className) && !isToolFrame(tf.className)) {
                        app.add(tf);
                    }
                }
                Block b = new Block();
                b.kind = kindFromSignature(sig);
                b.syntheticSampler = true;
                b.threadId = partial.threadId;
                b.threadName = worker;
                b.startMs = s;
                b.endMs = e;
                b.startNanos = s * 1_000_000L;
                b.endNanos = e * 1_000_000L;
                b.durationNanos = (e - s) * 1_000_000L;
                b.frames = frames;
                b.topFrame = app.isEmpty() ? (parsed.isEmpty() ? null : parsed.get(0)) : app.get(0);
                b.callerFrame = app.size() > 1 ? app.get(1) : null;
                b.primitiveFrame = frames.isEmpty() ? null : frames.get(0);
                b.signature = signatureOf(b.topFrame);
                b.agentInternal = false;
                b.agentInternalIdle = false;
                b.idleWait = false;
                out.add(b);
            }
        }
    }

    /**
     * Ha bloco JFR real (qualquer tipo de bloqueio, nao ocioso) do mesmo worker sobreposto
     * ao episodio? Se sim, a evidencia real ja existe e nao se sintetiza nada para o worker.
     */
    private static boolean hasRealBlock(List<Block> realBlocks, String worker, long epStart, long epEnd) {
        if (realBlocks == null) {
            return false;
        }
        for (Block b : realBlocks) {
            if (b.idleWait) {
                continue;
            }
            if (b.threadName == null || !b.threadName.equals(worker)) {
                continue;
            }
            if (b.endMs >= epStart && b.startMs <= epEnd) {
                return true;
            }
        }
        return false;
    }

    private static String kindFromSignature(String sig) {
        String s = sig == null ? "" : sig;
        if (s.contains("Thread.sleep") || s.contains("TimeUnit.sleep") || s.contains(".sleep:")) {
            return "jdk.ThreadSleep";
        }
        if (s.contains("park")) {
            return "jdk.ThreadPark";
        }
        if (s.contains("wait") || s.contains("await")) {
            return "jdk.JavaMonitorWait";
        }
        return "sampler";
    }

    private static List<TopFrame> parseSigEntries(String sig) {
        List<TopFrame> out = new ArrayList<>();
        if (sig == null) {
            return out;
        }
        for (String raw : sig.split(" <- ")) {
            TopFrame f = parseSigFrame(raw.trim());
            if (f != null) {
                out.add(f);
            }
        }
        return out;
    }

    static TopFrame parseSigFrame(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        int line = -1;
        String head = raw;
        int colon = raw.lastIndexOf(':');
        if (colon > 0) {
            String tail = raw.substring(colon + 1);
            // Linha pode ser negativa (ex.: java.lang.Thread.sleep:-2 = metodo nativo).
            int start = tail.startsWith("-") ? 1 : 0;
            boolean digits = tail.length() > start;
            for (int i = start; i < tail.length(); i++) {
                if (!Character.isDigit(tail.charAt(i))) {
                    digits = false;
                    break;
                }
            }
            if (digits) {
                try {
                    line = Integer.parseInt(tail);
                } catch (NumberFormatException ignored) {
                    line = -1;
                }
                head = raw.substring(0, colon);
            }
        }
        int dot = head.lastIndexOf('.');
        if (dot <= 0 || dot + 1 >= head.length()) {
            return null;
        }
        TopFrame f = new TopFrame();
        f.className = head.substring(0, dot);
        f.method = head.substring(dot + 1);
        f.line = line;
        if (line >= 0) {
            int ld = f.className.lastIndexOf('.');
            String simple = ld >= 0 ? f.className.substring(ld + 1) : f.className;
            f.file = simple + ".java";
        }
        return f;
    }

    private static AgentInfo readInfo(RecordedEvent event) {
        AgentInfo i = new AgentInfo();
        i.version = safeString(event, "version");
        i.mode = safeString(event, "mode");
        i.jdk = safeString(event, "jdk");
        i.propagate = safeString(event, "propagate");
        i.blockThresholdMs = safeLong(event, "blockThresholdMs");
        i.taskMinDurationMs = safeLong(event, "taskMinDurationMs");
        i.taskEventMode = safeString(event, "taskEventMode");
        i.poolScope = safeString(event, "poolScope");
        i.parallelism = safeInt(event, "parallelism");
        i.poolSize = safeInt(event, "poolSize");
        i.starvation = safeBoolean(event, "starvation");
        i.jfrFile = safeString(event, "jfrFile");
        i.jfrMaxSize = safeString(event, "jfrMaxSize");
        i.jfrMaxAge = safeString(event, "jfrMaxAge");
        i.detectMode = safeString(event, "detectMode");
        return i;
    }

    private static Block readBlock(RecordedEvent event, String kind) {
        Block b = new Block();
        b.kind = kind;
        try {
            b.threadId = event.getThread() != null ? event.getThread().getJavaThreadId() : -1L;
            b.threadName = event.getThread() != null ? event.getThread().getJavaName() : null;
        } catch (RuntimeException ignored) {
        }
        try {
            java.time.Instant blockStart = event.getStartTime();
            java.time.Instant blockEnd = event.getEndTime();
            b.startMs = blockStart.toEpochMilli();
            b.endMs = blockEnd.toEpochMilli();
            b.startNanos = blockStart.getEpochSecond() * 1_000_000_000L + blockStart.getNano();
            b.endNanos = blockEnd.getEpochSecond() * 1_000_000_000L + blockEnd.getNano();
        } catch (RuntimeException ignored) {
        }
        try {
            b.durationNanos = event.getDuration().toNanos();
        } catch (RuntimeException ignored) {
        }
        if (b.durationNanos == 0L) {
            b.durationNanos = Math.max(0L, b.endMs - b.startMs) * 1_000_000L;
        }
        b.frames = formatFrames(event);
        b.signature = signatureOf(b.frames);
        b.primitiveFrame = readPrimitiveFrame(event);
        boolean[] topNonJdkIsTool = new boolean[1];
        List<TopFrame> appFrames = readAppFrames(event, topNonJdkIsTool);
        b.topFrame = appFrames.isEmpty() ? null : appFrames.get(0);
        b.callerFrame = appFrames.size() > 1 ? appFrames.get(1) : null;
        // AGENT-INTERNAL: o primeiro frame nao-JDK da pilha pertence ao agente/bootstrap.
        // Vale tambem quando ha frames de aplicacao abaixo (ex.: help-join que chamou o
        // agente e esperou o emit): a contencao acontece DENTRO do codigo do agente.
        b.agentInternal = topNonJdkIsTool[0];
        b.agentInternalIdle = b.agentInternal && isIdleInternal(event, kind);
        b.idleWait = readIdleWait(event);
        return b;
    }

    /** Primeiro frame real da pilha (inclusive JDK), pulando apenas frames do proprio agente. */
    private static String readPrimitiveFrame(RecordedEvent event) {
        try {
            if (event.getStackTrace() == null) {
                return null;
            }
            for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                String type = frameType(frame);
                if (type == null) {
                    continue;
                }
                if (isToolFrame(stripClassLoader(type))) {
                    continue;
                }
                String method = frame.getMethod() != null ? frame.getMethod().getName() : "<unknown>";
                return frameText(type, method, frame.getLineNumber());
            }
        } catch (RuntimeException ignored) {
            return null;
        }
        return null;
    }

    /** Sleep periodico do proprio agente (sampler/dump), nao contencao da aplicacao. */
    private static boolean isIdleInternal(RecordedEvent event, String kind) {
        if (!"jdk.ThreadSleep".equals(kind)) {
            return false;
        }
        try {
            if (event.getStackTrace() == null) {
                return false;
            }
            for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                String type = frameType(frame);
                if (type == null || !isToolFrame(stripClassLoader(type))) {
                    continue;
                }
                String method = frame.getMethod() != null ? frame.getMethod().getName() : "";
                if ("sleepQuietly".equals(method) || "dumpLoop".equals(method)) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
            return false;
        }
        return false;
    }

    /** Worker ocioso: topo nao e sleep e awaitWork aparece nos 4 primeiros frames da pilha bruta. */
    private static boolean readIdleWait(RecordedEvent event) {
        try {
            if (event.getStackTrace() == null) {
                return false;
            }
            List<RecordedFrame> raw = event.getStackTrace().getFrames();
            if (raw.isEmpty()) {
                return false;
            }
            String top = raw.get(0).getMethod() != null ? raw.get(0).getMethod().getName() : "";
            if (top.contains("afterSleep") || top.contains("sleep")) {
                return false;
            }
            for (int i = 0; i < Math.min(4, raw.size()); i++) {
                if (raw.get(i).getMethod() != null && raw.get(i).getMethod().getName().contains("awaitWork")) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
            return false;
        }
        return false;
    }

    /**
     * Pilha sem java.* e jdk.*: frames de aplicacao (ate 3) e sinaliza se o primeiro
     * frame nao-JDK pertence ao agente/bootstrap (regra de AGENT-INTERNAL por posicao).
     */
    private static List<TopFrame> readAppFrames(RecordedEvent event, boolean[] topNonJdkIsTool) {
        List<TopFrame> out = new ArrayList<>();
        boolean seenNonJdk = false;
        try {
            if (event.getStackTrace() == null) {
                return out;
            }
            for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                String type = frameType(frame);
                if (type == null || isJdkFrame(type)) {
                    continue;
                }
                String className = stripClassLoader(type);
                if (isToolFrame(className)) {
                    if (!seenNonJdk) {
                        topNonJdkIsTool[0] = true;
                    }
                    seenNonJdk = true;
                    continue;
                }
                seenNonJdk = true;
                String method = frame.getMethod() != null ? frame.getMethod().getName() : "<unknown>";
                int line = frame.getLineNumber();
                String simple = className;
                int dot = simple.lastIndexOf('.');
                if (dot >= 0) {
                    simple = simple.substring(dot + 1);
                }
                TopFrame f = new TopFrame();
                f.className = className;
                f.method = method;
                f.line = line >= 0 ? line : -1;
                f.file = line >= 0 ? simple + ".java" : null;
                out.add(f);
                if (out.size() >= 3) {
                    break;
                }
            }
        } catch (RuntimeException ignored) {
            return out;
        }
        return out;
    }

    /**
     * Classe do frame. RecordedFrame.getType() devolve "Interpreted" em algumas JDKs;
     * o nome real vem de getMethod().getType().getName().
     */
    private static String frameType(RecordedFrame frame) {
        try {
            if (frame.getMethod() != null && frame.getMethod().getType() != null) {
                String name = frame.getMethod().getType().getName();
                if (name != null && !name.isEmpty()) {
                    return name;
                }
            }
        } catch (RuntimeException ignored) {
            // usa getType()
        }
        return frame.getType();
    }

    private static String stripClassLoader(String type) {
        int slash = type.lastIndexOf('/');
        return slash >= 0 ? type.substring(slash + 1) : type;
    }

    private static boolean isToolFrame(String className) {
        return className.startsWith(AGENT_PKG) || className.startsWith(BOOTSTRAP_PKG);
    }

    /** Rotulo do tipo de bloqueio para texto: jdk.ThreadSleep -> Thread.sleep. */
    private static String labelOf(String kind) {
        if (kind == null) {
            return "";
        }
        String name = kind.startsWith("jdk.") ? kind.substring(4) : kind;
        return switch (name) {
            case "ThreadSleep" -> "Thread.sleep";
            case "ThreadPark" -> "ThreadPark";
            case "JavaMonitorEnter" -> "JavaMonitorEnter";
            case "JavaMonitorWait" -> "JavaMonitorWait";
            default -> name;
        };
    }

    /** Assinatura de bloqueio do nivel 2: classe.metodo (+ arquivo:linha quando disponivel). */
    private static String signatureOf(TopFrame f) {
        if (f == null) {
            return "<sem stack>";
        }
        String frame = f.className + "." + f.method;
        if (f.file != null) {
            frame += " (" + f.file + ":" + f.line + ")";
        }
        return frame;
    }

    private static String topFrameText(TopFrame f) {
        if (f == null) {
            return "";
        }
        String frame = f.className + "." + f.method;
        if (f.file != null) {
            frame += " (" + f.file + ":" + f.line + ")";
        }
        return frame;
    }

    private static List<String> formatFrames(RecordedEvent event) {
        List<String> out = new ArrayList<>();
        try {
            if (event.getStackTrace() == null) {
                return out;
            }
            boolean lastWasJdk = false;
            for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                String type = frameType(frame);
                boolean jdkFrame = isJdkFrame(type);
                if (jdkFrame) {
                    if (!lastWasJdk) {
                        out.add("...");
                    }
                    lastWasJdk = true;
                    continue;
                }
                lastWasJdk = false;
                String method = frame.getMethod() != null ? frame.getMethod().getName() : "<unknown>";
                out.add(frameText(type, method, frame.getLineNumber()));
            }
            if (out.size() > 1 && "...".equals(out.get(out.size() - 1))) {
                out.remove(out.size() - 1);
            }
            if (out.size() > 1 && "...".equals(out.get(0))) {
                out.remove(0);
            }
        } catch (RuntimeException ignored) {
            return List.of();
        }
        return out;
    }

    private static boolean isJdkFrame(String type) {
        return type.startsWith("java.") || type.startsWith("jdk.") || type.startsWith("sun.")
                || type.startsWith("com.sun.") || type.startsWith("java.base/");
    }

    private static String frameText(String type, String method, int line) {
        String simple = type;
        int slash = simple.lastIndexOf('/');
        if (slash >= 0) {
            simple = simple.substring(slash + 1);
        }
        int dot = simple.lastIndexOf('.');
        if (dot >= 0) {
            simple = simple.substring(dot + 1);
        }
        String where = line >= 0 ? simple + ".java:" + line : simple + ":" + line;
        return type + "." + method + "(" + where + ")";
    }

    private static String signatureOf(List<String> frames) {
        for (String frame : frames) {
            if (!"...".equals(frame)) {
                return frame;
            }
        }
        return "<sem stack>";
    }

    private static String safeString(RecordedEvent event, String field) {
        try {
            return event.getString(field);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long safeLong(RecordedEvent event, String field) {
        try {
            return event.getLong(field);
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static int safeInt(RecordedEvent event, String field) {
        try {
            return event.getInt(field);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static boolean safeBoolean(RecordedEvent event, String field) {
        try {
            return event.getBoolean(field);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String render(List<Path> files, Options opts, AgentInfo info, List<Task> tasks,
            Map<String, EndpointAgg> endpoints, Map<String, RequestAgg> requests,
            List<Block> unattributed, Map<String, Long> unattributedReasons,
            Map<String, Long> discarded, long attributedEvents, long attributedNanos,
            long taskEvents, long taskNanos, long agentInternalEvents, long agentInternalNanos,
            long agentInternalIdleEvents, long agentInternalIdleNanos,
            long agentInternalContentionEvents, long agentInternalContentionNanos,
            long unattributedCount, long thresholdMs, long minMs, String poolScope,
            List<StarvationEpisode> episodes,
            long recordingStartMs, long recordingEndMs, long inScopeEvents, long inScopeNanos,
            boolean hasTaskStarts) {
        StringBuilder sb = new StringBuilder();
        // 1. Cabecalho
        sb.append("commonpool-doctor report\n");
        sb.append("arquivos: ");
        for (int i = 0; i < files.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(files.get(i).toString());
        }
        sb.append("\n");
        sb.append("gerado em: ").append(formatInstant(Instant.now())).append("\n");
        long windowStart = Long.MAX_VALUE;
        long windowEnd = Long.MIN_VALUE;
        for (Task t : tasks) {
            windowStart = Math.min(windowStart, t.startMs);
            windowEnd = Math.max(windowEnd, t.endMs);
        }
        if (recordingStartMs > 0L && recordingEndMs >= recordingStartMs) {
            sb.append("janela da gravacao: ").append(formatEpochMs(recordingStartMs)).append(" .. ")
                    .append(formatEpochMs(recordingEndMs)).append(" (duracao ")
                    .append(recordingEndMs - recordingStartMs).append(" ms)\n");
        } else {
            sb.append("janela da gravacao: (sem eventos JFR)\n");
        }
        int partialTaskCount = 0;
        for (Task t : tasks) {
            if (t.partial) partialTaskCount++;
        }
        if (windowStart != Long.MAX_VALUE) {
            sb.append("janela de tarefas: ").append(formatEpochMs(windowStart)).append(" .. ")
                    .append(formatEpochMs(windowEnd)).append(" (duracao ")
                    .append(windowEnd - windowStart).append(" ms; CpDTaskExec")
                    .append(partialTaskCount > 0 ? " + " + partialTaskCount + " parcial(is) CpDTaskStart" : "")
                    .append(")\n");
        } else {
            sb.append("janela de tarefas: (sem tarefas CpDTaskExec/CpDTaskStart)\n");
        }
        if (info != null) {
            sb.append("agente: version=").append(nz(info.version))
                    .append(" mode=").append(nz(info.mode))
                    .append(" jdk=").append(nz(info.jdk))
                    .append(" propagate=").append(nz(info.propagate))
                    .append(" blockThresholdMs=").append(info.blockThresholdMs)
                    .append(" taskMinDurationMs=").append(info.taskMinDurationMs)
                    .append(" taskEventMode=").append(nz(info.taskEventMode))
                    .append(" poolScope=").append(nz(info.poolScope))
                    .append(" starvation=").append(info.starvation)
                    .append(" detectMode=").append(nz(info.detectMode))
                    .append("\n");
        } else {
            sb.append("agente: (sem CpDAgentInfo)\n");
        }

        // 2. Resumo
        List<Long> perRequestMs = new ArrayList<>();
        for (RequestAgg r : requests.values()) {
            perRequestMs.add(r.blockedNanos / 1_000_000L);
        }
        long unattributedNanos = 0L;
        for (Block b : unattributed) {
            unattributedNanos += b.durationNanos;
        }
        sb.append("\nRESUMO\n");
        sb.append("Endpoints com bloqueio no pool ........ ").append(endpoints.size()).append("\n");
        // Niveis separados explicitamente: com contexto (nivel 1), sem contexto tarefa+stack (nivel 2) e nao atribuidos (nivel 3).
        sb.append("Eventos com contexto .................. ").append(attributedEvents).append("\n");
        sb.append("Eventos sem contexto (tarefa+stack) ... ").append(taskEvents).append("\n");
        sb.append("Eventos internos do agente ............ ").append(agentInternalEvents)
                .append(" (fora do gate)\n");
        sb.append("  internos ociosos (sleep periodico) .. ").append(agentInternalIdleEvents)
                .append(" / ").append(agentInternalIdleNanos / 1_000_000L).append(" ms\n");
        sb.append("  internos contencao real ............. ").append(agentInternalContentionEvents)
                .append(" / ").append(agentInternalContentionNanos / 1_000_000L).append(" ms\n");
        sb.append("Eventos de bloqueio (>= ").append(minMs).append(" ms) ........ ")
                .append(attributedEvents + taskEvents).append("\n");
        sb.append("Eventos de bloqueio vistos (total) .... ")
                .append(attributedEvents + taskEvents + agentInternalEvents + unattributed.size())
                .append(" (com contexto ").append(attributedEvents)
                .append(" + sem contexto ").append(taskEvents)
                .append(" + internos do agente ").append(agentInternalEvents)
                .append(" + nao atribuidos ").append(unattributed.size()).append(")\n");
        sb.append("Eventos no escopo do pool ............. ").append(inScopeEvents)
                .append(" / ").append(inScopeNanos / 1_000_000L).append(" ms\n");
        sb.append("  descartados no escopo: abaixo do limite ").append(discarded.getOrDefault("below-threshold", 0L))
                .append(", ocisos ").append(discarded.getOrDefault("idle-worker", 0L))
                .append(", fora de tarefa ").append(discarded.getOrDefault("outside-task", 0L))
                .append(", sem snapshot ").append(discarded.getOrDefault("no-snapshot", 0L))
                .append("\n");
        sb.append("  fora do escopo: nao-worker ").append(discarded.getOrDefault("non-worker-thread", 0L))
                .append(", pool-out-of-scope ").append(discarded.getOrDefault("pool-out-of-scope", 0L)).append("\n");
        sb.append("Thread-time bloqueado (contexto) ...... ").append(attributedNanos / 1_000_000L).append(" ms (soma das duracoes)\n");
        sb.append("Thread-time bloqueado (sem contexto) .. ").append(taskNanos / 1_000_000L).append(" ms (soma das duracoes)\n");
        sb.append("Thread-time bloqueado (agente) ........ ").append(agentInternalNanos / 1_000_000L).append(" ms (soma das duracoes)\n");
        sb.append("Bloqueio por request (p95 / p99) ...... ").append(percentile(perRequestMs, 95)).append(" ms / ")
                .append(percentile(perRequestMs, 99)).append(" ms (contexto apenas)\n");
        sb.append("Requests afetados ..................... ").append(requests.size()).append("\n");
        long confirmedEpisodes = countConfirmed(episodes);
        sb.append("Episodios de starvation ............... ").append(episodes.size())
                .append(" (BLOCKED_ALL ").append(countKind(episodes, 0)).append(", SATURATED ").append(countKind(episodes, 1))
                .append("; confirmados ").append(confirmedEpisodes)
                .append(", candidatos ").append(episodes.size() - confirmedEpisodes).append(")\n");
        sb.append("Tarefas parciais (em andamento) ....... ").append(partialTaskCount).append("\n");
        sb.append("Contexto de request nos bloqueios ..... ").append(attributedEvents > 0L ? "present" : "none").append("\n");
        sb.append("Eventos sem contexto de request ....... ").append(taskEvents)
                .append(" / ").append(taskNanos / 1_000_000L).append(" ms (nao inventa request/endpoint)\n");
        sb.append("Nao atribuido ......................... ").append(unattributed.size()).append(" eventos / ")
                .append(unattributedNanos / 1_000_000L).append(" ms\n");
        if (info != null) {
            sb.append("parallelism do commonPool ............. ").append(info.parallelism)
                    .append(" (poolSize na inicializacao: ").append(info.poolSize).append(")\n");
        }

        // 3. Por endpoint
        List<EndpointAgg> sortedEndpoints = new ArrayList<>(endpoints.values());
        sortedEndpoints.sort(Comparator.comparingLong((EndpointAgg a) -> a.blockedNanos).reversed()
                .thenComparing(a -> a.endpoint));
        sb.append("\nPOR ENDPOINT\n");
        sb.append("ENDPOINT            EVENTOS  BLOQUEADO  p95/EVENTO  MAX/REQUEST  REQUESTS  TOP STACK\n");
        for (EndpointAgg a : sortedEndpoints) {
            long maxPerRequest = 0L;
            for (long v : a.perRequestNanos.values()) {
                maxPerRequest = Math.max(maxPerRequest, v / 1_000_000L);
            }
            sb.append(pad(a.endpoint, 19)).append(" ")
                    .append(a.events).append("  ")
                    .append(a.blockedNanos / 1_000_000L).append(" ms  ")
                    .append(percentile(a.eventMs, 95)).append(" ms  ")
                    .append(maxPerRequest).append(" ms  ")
                    .append(a.perRequestNanos.size()).append("  ")
                    .append(topSignature(a)).append("\n");
        }
        if (sortedEndpoints.isEmpty()) {
            sb.append("(nenhum endpoint com bloqueio atribuido)\n");
        }

        // 4. Top stacks por endpoint
        sb.append("\nTOP STACKS POR ENDPOINT\n");
        for (EndpointAgg a : sortedEndpoints) {
            List<StackAgg> stacks = new ArrayList<>(a.stacks.values());
            stacks.sort(Comparator.comparingLong((StackAgg s) -> s.blockedNanos).reversed()
                    .thenComparingLong(s -> s.count).reversed()
                    .thenComparing(s -> s.signature));
            if (CONFIDENCE_TASK.equals(a.confidence)) {
                // Nivel 2: grupo proprio, agrupado por assinatura de bloqueio (blockedMs desc).
                sb.append(a.endpoint).append("  ").append(a.events).append(" eventos, ")
                        .append(a.blockedNanos / 1_000_000L).append(" ms\n");
                if (a.taskThread != null) {
                    sb.append("  tarefa: ").append(a.taskThread).append(", ")
                            .append(timeOfDay(a.taskStartEpochMs)).append("-")
                            .append(timeOfDay(a.taskEndEpochMs)).append("\n");
                }
                int shownTask = 0;
                for (StackAgg s : stacks) {
                    if (shownTask++ >= Math.max(0, opts.top)) {
                        break;
                    }
                    String sig = s.topFrame != null ? topFrameText(s.topFrame) : s.signature;
                    sb.append("  ").append(nz(s.kindLabel)).append(" em ").append(sig).append("\n");
                    if (s.primitiveFrame != null) {
                        sb.append("    primitivo: ").append(s.primitiveFrame).append("\n");
                    }
                    sb.append("    ").append(s.count).append(" eventos, ")
                            .append(s.blockedNanos / 1_000_000L).append(" ms");
                    if (s.callerFrame != null) {
                        sb.append(", chamado por ").append(topFrameText(s.callerFrame));
                    }
                    sb.append("\n");
                }
                continue;
            }
            sb.append(a.endpoint).append("\n");
            int shown = 0;
            for (StackAgg s : stacks) {
                if (shown++ >= Math.max(0, opts.top)) {
                    break;
                }
                sb.append("  ").append(s.count).append(" eventos, ").append(s.blockedNanos / 1_000_000L)
                        .append(" ms - ").append(s.signature).append("\n");
                if (s.primitiveFrame != null) {
                    sb.append("    primitivo: ").append(s.primitiveFrame).append("\n");
                }
                if (!opts.noStacks) {
                    int frames = Math.min(s.frames.size(), Math.max(0, opts.maxStackFrames));
                    for (int i = 0; i < frames; i++) {
                        sb.append("    ").append(s.frames.get(i)).append("\n");
                    }
                }
            }
        }

        // 5. Starvation (episodios do sampler, WP2)
        sb.append("\nSTARVATION\n");
        if (episodes.isEmpty()) {
            sb.append(info != null && !info.starvation
                    ? "sampler desligado (starvation.enabled=false)\n"
                    : "nenhum episodio registrado\n");
        } else {
            for (StarvationEpisode ep : episodes) {
                sb.append(formatEpochMs(ep.startMs)).append(" ").append(kindName(ep.kind))
                        .append(" duracao=").append(ep.durationMs).append("ms")
                        .append(" peakQueued=").append(ep.peakQueued)
                        .append(" parallelism=").append(ep.parallelism)
                        .append(" poolSize=").append(ep.poolSize);
                if (ep.partial) sb.append(" partial");
                sb.append(" workersBloqueados=").append(ep.effectiveBlockedWorkers()).append("/").append(ep.requiredBlockedWorkers)
                        .append(String.format(Locale.ROOT, " (razao %.2f)", ep.blockedRatio))
                        .append(" samples=").append(ep.blockedSamples).append("/").append(ep.samples)
                        .append(" pico=").append(ep.blockedThreadCount)
                        .append(" fonte=").append(ep.confirmationSource)
                        .append(ep.confirmed ? " confirmado" : " candidato (nao confirmado)");
                if (ep.confirmed && "none".equals(ep.requestContext)) {
                    sb.append(" sem-contexto-de-request");
                }
                sb.append("\n");
            }
        }

        // 6. Requests afetados
        sb.append("\nREQUESTS AFETADOS\n");
        if (opts.requests) {
            List<RequestAgg> sortedRequests = new ArrayList<>(requests.values());
            sortedRequests.sort(Comparator.comparingLong((RequestAgg r) -> r.blockedNanos).reversed()
                    .thenComparing(r -> r.requestId));
            for (RequestAgg r : sortedRequests) {
                sb.append(r.requestId).append(" ").append(nz(r.traceId)).append(" ").append(r.endpoint)
                        .append(" ").append(r.blockedNanos / 1_000_000L).append(" ms ")
                        .append(r.events).append(" eventos ").append(r.firstStack).append("\n");
            }
            if (sortedRequests.isEmpty()) {
                sb.append("(nenhum request afetado)\n");
            }
        } else {
            sb.append("(use --requests para a tabela por request)\n");
        }

        // 7. Nao atribuido
        sb.append("\nNAO ATRIBUIDO\n");
        sb.append(unattributed.size()).append(" eventos / ").append(unattributedNanos / 1_000_000L).append(" ms\n");
        for (Map.Entry<String, Long> e : unattributedReasons.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\n");
        }
        Map<String, StackAgg> unattributedStacks = new HashMap<>();
        for (Block b : unattributed) {
            StackAgg s = unattributedStacks.computeIfAbsent(b.signature, k -> {
                StackAgg x = new StackAgg();
                x.signature = b.signature;
                x.frames = b.frames;
                return x;
            });
            s.count++;
            s.blockedNanos += b.durationNanos;
        }
        List<StackAgg> unattributedSorted = new ArrayList<>(unattributedStacks.values());
        unattributedSorted.sort(Comparator.comparingLong((StackAgg s) -> s.blockedNanos).reversed()
                .thenComparing(s -> s.signature));
        int shownUnattributed = 0;
        for (StackAgg s : unattributedSorted) {
            if (shownUnattributed++ >= Math.max(0, opts.top)) {
                break;
            }
            sb.append("  ").append(s.count).append(" eventos, ").append(s.blockedNanos / 1_000_000L)
                    .append(" ms - ").append(s.signature).append("\n");
        }

        // 8. Observacoes
        sb.append("\nOBSERVACOES\n");
        List<String> observations = observations(info, thresholdMs, poolScope, discarded, attributedEvents,
                taskEvents, agentInternalEvents, agentInternalIdleEvents, agentInternalContentionEvents,
                unattributedCount, hasTaskStarts);
        if (partialTaskCount > 0) {
            observations.add(partialTaskCount + " tarefa(s) em andamento no fim da gravacao (CpDTaskStart sem CpDTaskExec) tratada(s) como parcial(is) ate o fim da gravacao");
        }
        if (attributedEvents == 0L && taskEvents > 0L) {
            observations.add("bloqueios sem contexto de request (" + taskEvents + " eventos / "
                    + (taskNanos / 1_000_000L) + " ms): sem request/endpoint; nao inventa request e nao conta em requestsAffected");
        }
        if (observations.isEmpty()) {
            sb.append("(nenhuma)\n");
        } else {
            for (String observation : observations) {
                sb.append("- ").append(observation).append("\n");
            }
        }

        if (opts.explain) {
            sb.append("\nEXPLAIN\n");
            sb.append("regra: bloqueio atribuido a tarefa da mesma thread em que o INICIO do bloqueio cai dentro do intervalo da tarefa (tol. 10 ms em parede; fim do bloco nao exigido); vence a mais interna; worker ocioso em awaitWork/runWorker nao e atribuido; vence a mais interna (maior inicio, menor duracao); poolScope=").append(poolScope)
                    .append("; threshold efetivo=").append(minMs).append(" ms (block.threshold=").append(thresholdMs).append(")\n");
            sb.append("camadas: nivel 1 contexto (snapshot com request/endpoint) -> endpoint e request, confianca alta; nivel 2 tarefa+stack (snapshot vazio, tarefa casada por thread+intervalo) -> endpoint <sem-contexto> com thread e intervalo da tarefa, agrupado por assinatura de bloqueio (topFrame fora de java/jdk/agente) e com o 2o frame da aplicacao como chamado por, confianca media, nunca inventa endpoint/request; nivel 3 temporal (sem tarefa) -> nao atribuido outside-task, confianca nenhuma, sem promocao por proximidade entre threads\n");
            sb.append("gate blockedEvents = nivel 1 + nivel 2 (bloqueio sem contexto continua sendo bloqueio no pool); requestsAffected, blockedMsPerRequestP95 e maxBlockedMsPerRequest = nivel 1 apenas (sem contexto nao ha request)\n");
            for (Map.Entry<String, Long> e : discarded.entrySet()) {
                sb.append("descartado ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
            }
            sb.append("atribuidos nivel 1 (contexto): ").append(attributedEvents).append("\n");
            sb.append("atribuidos nivel 2 (tarefa+stack): ").append(taskEvents).append("\n");
            sb.append("atribuidos: ").append(attributedEvents + taskEvents).append("\n");
            sb.append("primitivo: cada stack traz primitiveFrame = primeiro frame real da pilha (inclusive JDK), pulando apenas frames do agente; topFrame/signature continuam sendo o primeiro frame de aplicacao\n");
            sb.append("bucket AGENT-INTERNAL (frames so do agente, fora do gate): ").append(agentInternalEvents).append(" eventos / ")
                    .append(agentInternalNanos / 1_000_000L).append(" ms (ociosos: ").append(agentInternalIdleEvents)
                    .append(" eventos / ").append(agentInternalIdleNanos / 1_000_000L).append(" ms; contencao real: ")
                    .append(agentInternalContentionEvents).append(" eventos / ").append(agentInternalContentionNanos / 1_000_000L)
                    .append(" ms); bloqueios nivel 2 sao agrupados por assinatura do topFrame e mostram o 2o frame da aplicacao como chamado por\n");
            sb.append("starvation: episodio do sampler e candidato; com amostras do sampler (samples > 0) so fica confirmado pelo sampler quando o pico de workers distintos do commonPool bloqueados (WAITING/TIMED_WAITING/BLOCKED, fora de awaitWork, ou RUNNABLE em I/O nativo bloqueante como socket/arquivo) atinge >= max(1, min(parallelism-1, ceil(2*parallelism/3))) e >= 80% das amostras tem >= esse minimo (fonte sampler); se as amostras nao confirmam, vale a rede de seguranca por eventos JFR reais (nao ociosos, nao sinteticos) com >= requiredBlockedWorkers workers do commonPool SIMULTANEAMENTE bloqueados em um trecho continuo >= 500 ms (= minDuration padrao do sampler; exige simultaneidade, nao apenas workers distintos ao longo do episodio) (fonte jfr-simultaneous); sem amostras (agente antigo/fixture) usa sobreposicao de eventos de bloqueio JFR reais (nao ociosos) de >= requiredBlockedWorkers workers (fonte jfr-overlap); eventos de qualquer camada contam; blocos sinteticos so sao gerados para episodio confirmado com fonte sampler e worker com tarefa parcial sem qualquer bloco JFR real sobreposto; eventos malformados (negativos/blockedSamples > samples) sao normalizados e nunca confirmam; blockedWorkers = workers distintos com bloco JFR real; workersBloqueados/blockedRatio usam o pico do sampler (blockedThreadCount) quando fonte sampler, senao blockedWorkers; candidato fica visivel no JSON e no texto, mas nao e confirmado; por padrao starvationConfirmed=0 derruba o gate (use --allow-starvation para optar por nao falhar); sem contexto de request e exposto explicitamente (requestContext) e nunca inventa request/endpoint\n");
            for (StarvationEpisode ep : episodes) {
                sb.append("episodio ").append(kindName(ep.kind)).append(" em ").append(formatEpochMs(ep.startMs))
                        .append(" (").append(ep.durationMs).append(" ms): ")
                        .append(ep.confirmed ? "confirmado" : "candidato")
                        .append(" (workers JFR reais ").append(ep.blockedWorkers)
                        .append(", efetivos ").append(ep.effectiveBlockedWorkers())
                        .append(", minimo ").append(ep.requiredBlockedWorkers)
                        .append(", razao ").append(String.format(Locale.ROOT, "%.2f", ep.blockedRatio))
                        .append(", parallelism ").append(ep.parallelism)
                        .append(", samples ").append(ep.blockedSamples).append("/").append(ep.samples)
                        .append(", pico ").append(ep.blockedThreadCount)
                        .append(", jfrSimultaneos ").append(ep.jfrSimultaneousWorkers)
                        .append(" (maior trecho ").append(ep.jfrSimultaneousMs).append(" ms)")
                        .append(", fonte ").append(ep.confirmationSource)
                        .append(", requestContext ").append(ep.requestContext).append(")\n");
            }
        }
        return sb.toString();
    }


    private static StarvationEpisode readStarvation(RecordedEvent event) {
        StarvationEpisode ep = new StarvationEpisode();
        ep.startMs = safeLong(event, "startEpochMillis");
        ep.durationMs = safeLong(event, "durationMillis");
        ep.kind = safeInt(event, "kind");
        ep.peakQueued = safeInt(event, "peakQueued");
        ep.parallelism = safeInt(event, "parallelism");
        ep.poolSize = safeInt(event, "poolSize");
        ep.activeAtPeak = safeInt(event, "activeAtPeak");
        ep.runningAtPeak = safeInt(event, "runningAtPeak");
        ep.stealDelta = safeLong(event, "stealDelta");
        ep.partial = safeBoolean(event, "partial");
        ep.samples = safeInt(event, "samples");
        ep.blockedSamples = safeInt(event, "blockedSamples");
        ep.blockedThreadCount = safeInt(event, "blockedThreadCount");
        ep.blockedStacks = safeString(event, "blockedStacks");
        // Validacao/normalizacao (D-36): contadores impossiveis nunca confirmam. O evento
        // continua no relatorio como candidato, com os valores normalizados.
        boolean bad = ep.durationMs < 0 || ep.samples < 0 || ep.blockedSamples < 0
                || ep.blockedThreadCount < 0 || ep.parallelism < 0 || ep.poolSize < 0
                || ep.peakQueued < 0 || ep.activeAtPeak < 0 || ep.runningAtPeak < 0
                || ep.blockedSamples > ep.samples;
        ep.malformed = bad;
        if (ep.durationMs < 0) ep.durationMs = 0;
        if (ep.samples < 0) ep.samples = 0;
        if (ep.blockedSamples < 0) ep.blockedSamples = 0;
        if (ep.blockedSamples > ep.samples) ep.blockedSamples = ep.samples;
        if (ep.blockedThreadCount < 0) ep.blockedThreadCount = 0;
        if (ep.parallelism < 0) ep.parallelism = 0;
        if (ep.poolSize < 0) ep.poolSize = 0;
        if (ep.peakQueued < 0) ep.peakQueued = 0;
        if (ep.activeAtPeak < 0) ep.activeAtPeak = 0;
        if (ep.runningAtPeak < 0) ep.runningAtPeak = 0;
        return ep;
    }

    /** Episódios parciais do mesmo início (maxEventInterval) viram um só: vale o mais longo. */
    static List<StarvationEpisode> mergeEpisodes(List<StarvationEpisode> raw) {
        List<StarvationEpisode> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparingLong((StarvationEpisode e) -> e.startMs)
                .thenComparingLong(e -> e.durationMs));
        List<StarvationEpisode> out = new ArrayList<>();
        for (StarvationEpisode e : sorted) {
            if (!out.isEmpty()) {
                StarvationEpisode last = out.get(out.size() - 1);
                long lastEnd = last.startMs + last.durationMs;
                // Parciais do mesmo episodio compartilham startMs, mas o sampler pode promover
                // SATURATED (1) -> BLOCKED_ALL (0) no meio: funde tambem por start igual.
                if (e.startMs <= lastEnd && (e.kind == last.kind || e.startMs == last.startMs)) {
                    last.kind = Math.min(last.kind, e.kind);
                    if (e.startMs + e.durationMs > lastEnd) {
                        last.durationMs = e.startMs + e.durationMs - last.startMs;
                    }
                    last.peakQueued = Math.max(last.peakQueued, e.peakQueued);
                    last.malformed = last.malformed || e.malformed;
                    last.activeAtPeak = Math.max(last.activeAtPeak, e.activeAtPeak);
                    last.runningAtPeak = Math.max(last.runningAtPeak, e.runningAtPeak);
                    last.partial = e.partial;
                    last.samples = Math.max(last.samples, e.samples);
                    last.blockedSamples = Math.max(last.blockedSamples, e.blockedSamples);
                    last.blockedThreadCount = Math.max(last.blockedThreadCount, e.blockedThreadCount);
                    last.blockedStacks = unionStackLines(last.blockedStacks, e.blockedStacks);
                    continue;
                }
            }
            out.add(e);
        }
        return out;
    }

    /**
     * Confirmacao do episodio (D-33/D-34/D-38): com amostras do sampler, confirma pela
     * fonte sampler quando ha >= 80% das amostras com bloqueio sustentado e pico >=
     * requiredBlockedWorkers. Se as amostras nao confirmam, rede de seguranca (D-38):
     * confirma pela fonte jfr-simultaneous quando eventos JFR reais (nao ociosos, nao
     * sinteticos) mostram >= requiredBlockedWorkers workers do commonPool bloqueados
     * simultaneamente por um trecho continuo >= JFR_SIMULTANEOUS_MIN_MS. Sem amostras
     * (agente antigo/fixture), mantem a regra legada de sobreposicao de eventos JFR
     * reais de >= requiredBlockedWorkers workers distintos ao longo do episodio (fonte
     * jfr-overlap). Blocos sinteticos nunca participam da confirmacao. Eventos de
     * qualquer camada contam (nivel 1, nivel 2 ou nao atribuido): a confirmacao olha o
     * fato de o worker estar bloqueado, nao a atribuicao. Nunca altera buckets.
     */
    static void confirmEpisodes(List<StarvationEpisode> episodes, List<Block> blocks, AgentInfo info) {
        confirmEpisodes(episodes, blocks, info, null);
    }

    static void confirmEpisodes(List<StarvationEpisode> episodes, List<Block> blocks, AgentInfo info,
            List<Task> tasks) {
        if (episodes == null) {
            return;
        }
        for (StarvationEpisode e : episodes) {
            int parallelism = e.parallelism > 0 ? e.parallelism : (info != null ? info.parallelism : 0);
            int required = requiredBlockedWorkers(parallelism);
            e.requiredBlockedWorkers = required;
            if (e.malformed) {
                // Contadores impossiveis (normalizados em readStarvation) nunca confirmam,
                // mesmo que apos a normalizacao parecessem sustentados.
                e.blockedWorkers = 0;
                e.confirmed = false;
                e.confirmationSource = "none";
                e.blockedRatio = 0.0;
                e.requestContext = "none";
                continue;
            }
            java.util.Set<String> workers = new java.util.HashSet<>();
            long epStartNanos = e.startMs * 1_000_000L;
            long epEndNanos = epStartNanos + Math.max(0L, e.durationMs) * 1_000_000L;
            if (required > 0 && blocks != null) {
                for (Block b : blocks) {
                    if (!isCommonWorker(b) || b.isIdleWait()) {
                        continue;
                    }
                    long bStart = b.startNanos;
                    long bEnd = Math.max(b.startNanos, b.endNanos);
                    if (bEnd >= epStartNanos && bStart <= epEndNanos) {
                        workers.add(b.threadName);
                    }
                }
            }
            e.blockedWorkers = workers.size();
            long[] sim = jfrSimultaneous(epStartNanos, epEndNanos, blocks, required);
            e.jfrSimultaneousWorkers = (int) sim[0];
            e.jfrSimultaneousMs = sim[1] / 1_000_000L;
            if (e.samples > 0) {
                // Confirmacao sustentada pelo sampler (D-33/D-37): >= 80% das amostras com
                // >= required workers bloqueados (inclui I/O nativo em RUNNABLE) e pico >= required.
                boolean sustained = samplerSustained(e.blockedSamples, e.samples);
                boolean enough = required > 0 && e.blockedThreadCount >= required;
                e.confirmed = sustained && enough;
                e.confirmationSource = e.confirmed ? "sampler" : "none";
                if (!e.confirmed && required > 0 && sim[1] >= JFR_SIMULTANEOUS_MIN_MS * 1_000_000L) {
                    // Rede de seguranca (D-38): ha amostras, mas a razao ficou < 80% (export
                    // cedo, fase sem bloqueio, frame nativo fora da allow-list). Confirma se
                    // eventos JFR reais provam >= required workers do commonPool bloqueados
                    // AO MESMO TEMPO por um trecho continuo >= minDuration padrao. Exigir
                    // simultaneidade (nao apenas workers distintos ao longo do episodio, que e
                    // a regra legada de samples == 0) evita trocar falso negativo por falso
                    // positivo. Blocos sinteticos nao participam.
                    e.confirmed = true;
                    e.confirmationSource = "jfr-simultaneous";
                }
            } else {
                // Fallback para agente antigo/sem amostras: sobreposicao de eventos JFR.
                e.confirmed = required > 0 && e.blockedWorkers >= required;
                e.confirmationSource = e.confirmed ? "jfr-overlap" : "none";
            }
            e.blockedRatio = e.effectiveBlockedRatio(parallelism);
            e.requestContext = episodeHasRequestContext(e, blocks, tasks) ? "present" : "none";
        }
    }

    /**
     * Mede, nos blocos JFR reais (nao ociosos, nao sinteticos) de workers do commonPool
     * recortados para a janela do episodio: [0] pico de workers distintos bloqueados ao
     * mesmo tempo; [1] maior trecho continuo (ns) em que >= required ficam simultaneamente
     * bloqueados. Intervalos do mesmo worker sao unidos antes da varredura (eventos
     * aninhados/duplicados da mesma thread nao contam em dobro). Fim processado antes de
     * inicio no mesmo instante; uma queda de zero duracao nao quebra o trecho continuo.
     */
    static long[] jfrSimultaneous(long epStartNanos, long epEndNanos, List<Block> blocks, int required) {
        long[] out = new long[] {0L, 0L};
        if (required <= 0 || blocks == null || epEndNanos <= epStartNanos) {
            return out;
        }
        java.util.Map<String, java.util.List<long[]>> byWorker = new java.util.HashMap<>();
        for (Block b : blocks) {
            if (!isCommonWorker(b) || b.isIdleWait() || b.syntheticSampler) {
                continue;
            }
            long s = Math.max(b.startNanos, epStartNanos);
            long en = Math.min(Math.max(b.startNanos, b.endNanos), epEndNanos);
            if (en <= s) {
                continue;
            }
            byWorker.computeIfAbsent(b.threadName, k -> new java.util.ArrayList<>()).add(new long[] {s, en});
        }
        if (byWorker.isEmpty()) {
            return out;
        }
        List<long[]> points = new ArrayList<>();
        for (java.util.List<long[]> iv : byWorker.values()) {
            iv.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
            long curS = iv.get(0)[0];
            long curE = iv.get(0)[1];
            for (int i = 1; i < iv.size(); i++) {
                long[] x = iv.get(i);
                if (x[0] <= curE) {
                    if (x[1] > curE) {
                        curE = x[1];
                    }
                } else {
                    points.add(new long[] {curS, 1});
                    points.add(new long[] {curE, -1});
                    curS = x[0];
                    curE = x[1];
                }
            }
            points.add(new long[] {curS, 1});
            points.add(new long[] {curE, -1});
        }
        points.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        int cur = 0;
        long prev = epStartNanos;
        long stretchStart = -1L;
        for (long[] p : points) {
            long t = p[0];
            if (t > prev) {
                if (cur > out[0]) {
                    out[0] = cur;
                }
                if (cur >= required) {
                    if (stretchStart < 0) {
                        stretchStart = prev;
                    }
                    if (t - stretchStart > out[1]) {
                        out[1] = t - stretchStart;
                    }
                } else {
                    stretchStart = -1L;
                }
                prev = t;
            }
            cur += (int) p[1];
        }
        return out;
    }

    /** Ha bloqueio nao ocioso de worker do commonPool sobreposto ao episodio com contexto de request? */
    private static boolean episodeHasRequestContext(StarvationEpisode e, List<Block> blocks, List<Task> tasks) {
        if (blocks == null || tasks == null) {
            return false;
        }
        long epStart = e.startMs;
        long epEnd = e.startMs + Math.max(0L, e.durationMs);
        for (Block b : blocks) {
            if (!isCommonWorker(b) || b.isIdleWait()) {
                continue;
            }
            if (b.endMs < epStart || b.startMs > epEnd) {
                continue;
            }
            for (Task t : tasks) {
                if (t.threadId != b.threadId || !t.hasSnapshot()) {
                    continue;
                }
                // Mesmo criterio de atribuicao: o INICIO do bloco dentro da tarefa (tol. 10 ms).
                if (b.startMs < t.startMs - 10L || b.startMs > t.endMs + 10L) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    /** Une linhas distintas de blockedStacks preservando ordem, limite 10. */
    private static String unionStackLines(String a, String b) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        addLines(set, a);
        addLines(set, b);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String s : set) {
            if (n > 0) {
                sb.append('\n');
            }
            sb.append(s);
            if (++n >= 10) {
                break;
            }
        }
        return sb.toString();
    }

    private static void addLines(java.util.Set<String> set, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        for (String line : text.split("\\n")) {
            if (line != null && !line.trim().isEmpty()) {
                set.add(line.trim());
            }
        }
    }

    /**
     * Duracao minima (ms) de bloqueio simultaneo observado no JFR para a confirmacao
     * secundaria (D-38): espelha o minDuration padrao do sampler (2 x starvation.interval
     * de 250 ms = 500 ms). Nao e um novo limiar de razao: o minimo de workers continua
     * sendo requiredBlockedWorkers; so se aplica quando ha amostras e o sampler nao confirmou.
     */
    static final long JFR_SIMULTANEOUS_MIN_MS = 500L;

    /**
     * Limiar de confirmacao por amostras: >= 80% das amostras do episodio com
     * bloqueio sustentado. Constante unica (evita copias divergentes); a validacao
     * de fronteira (4/5 confirma, 399/500 nao) fica em StarvationConfirmationTest.
     * Valores negativos ou blockedSamples > samples nunca confirmam.
     */
    static boolean samplerSustained(int blockedSamples, int samples) {
        if (samples <= 0 || blockedSamples < 0 || blockedSamples > samples) {
            return false;
        }
        return (long) blockedSamples * 5L >= (long) samples * 4L;
    }

    /**
     * Limiar calibrado: max(1, min(parallelism-1, ceil(2*parallelism/3))) para
     * parallelism >= 2; parallelism <= 1 nao confirma (0). Tabela: 2->1, 3->2,
     * 4->3, 5->4, 6->4, 7->5.
     */
    static int requiredBlockedWorkers(int parallelism) {
        if (parallelism <= 1) {
            return 0;
        }
        // Aritmetica em long: 2 * parallelism estoura int para parallelism > ~1.07e9.
        long twoThirdsCeil = (2L * parallelism + 2L) / 3L;
        return (int) Math.max(1L, Math.min((long) parallelism - 1L, twoThirdsCeil));
    }

    /** Worker do commonPool estrito: ForkJoinPool.commonPool-worker-<digitos>. */
    static boolean isCommonWorkerName(String name) {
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

    /** Worker de qualquer ForkJoinPool (common ou customizado, ex. ForkJoinPool-1-worker-1). */
    static boolean isForkJoinWorkerName(String name) {
        return name != null && name.startsWith("ForkJoinPool") && name.contains("-worker-");
    }

    private static boolean isCommonWorker(Block b) {
        return b != null && !b.agentInternal && isCommonWorkerName(b.threadName);
    }

    private static long countConfirmed(List<StarvationEpisode> episodes) {
        long n = 0;
        for (StarvationEpisode e : episodes) {
            if (e.confirmed) n++;
        }
        return n;
    }

    private static long countKind(List<StarvationEpisode> episodes, int kind) {
        long n = 0;
        for (StarvationEpisode e : episodes) {
            if (e.kind == kind) n++;
        }
        return n;
    }

    private static String kindName(int kind) {
        return kind == 1 ? "SATURATED" : "BLOCKED_ALL";
    }

    // ---- JSON schema v1 (doc 07 §2.3) ----

    static String renderJson(Analysis a) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"schemaVersion\": \"1\",\n");
        sb.append("  \"tool\": {\"name\": \"commonpool-doctor\", \"version\": \"").append(Main.version()).append("\"},\n");
        sb.append("  \"generatedAt\": \"").append(DateTimeFormatter.ISO_INSTANT.format(Instant.now())).append("\",\n");
        sb.append("  \"files\": [");
        for (int i = 0; i < a.files.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("\"").append(jsonEscape(a.files.get(i).getFileName().toString())).append("\"");
        }
        sb.append("],\n");
        // agent
        sb.append("  \"agent\": ");
        if (a.info == null) {
            sb.append("null,\n");
        } else {
            sb.append("{\"mode\": ").append(jsonString(a.info.mode))
                    .append(", \"jdk\": ").append(jsonString(a.info.jdk))
                    .append(", \"propagate\": ").append(jsonString(a.info.propagate))
                    .append(", \"blockThresholdMs\": ").append(a.info.blockThresholdMs)
                    .append(", \"poolScope\": ").append(jsonString(a.info.poolScope))
                    .append("},\n");
        }
        // window
        long wStart = Long.MAX_VALUE, wEnd = Long.MIN_VALUE;
        for (Task t : a.tasks) {
            wStart = Math.min(wStart, t.startMs);
            wEnd = Math.max(wEnd, t.endMs);
        }
        sb.append("  \"window\": ");
        if (wStart == Long.MAX_VALUE) {
            sb.append("{\"start\": null, \"end\": null},\n");
        } else {
            sb.append("{\"start\": \"").append(Instant.ofEpochMilli(wStart)).append("\", \"end\": \"")
                    .append(Instant.ofEpochMilli(wEnd)).append("\"},\n");
        }
        // D-33: janela real da gravacao JFR (todos os eventos) e janela de tarefas, aditivas.
        sb.append("  \"recordingWindow\": {\"startMs\": ")
                .append(a.recordingStartMs > 0L ? String.valueOf(a.recordingStartMs) : "null")
                .append(", \"endMs\": ")
                .append(a.recordingEndMs > 0L ? String.valueOf(a.recordingEndMs) : "null")
                .append("},\n");
        sb.append("  \"taskWindow\": ");
        if (wStart == Long.MAX_VALUE) {
            sb.append("{\"startMs\": null, \"endMs\": null},\n");
        } else {
            sb.append("{\"startMs\": ").append(wStart).append(", \"endMs\": ").append(wEnd).append("},\n");
        }
        // summary
        List<Long> perRequestMs = new ArrayList<>();
        long maxPerRequest = 0L;
        for (RequestAgg r : a.requests.values()) {
            long ms = r.blockedNanos / 1_000_000L;
            perRequestMs.add(ms);
            maxPerRequest = Math.max(maxPerRequest, ms);
        }
        sb.append("  \"summary\": {\"endpointsWithBlocking\": ").append(a.endpoints.size())
                .append(", \"blockEvents\": ").append(a.attributedEvents + a.taskEvents)
                .append(", \"noContextEvents\": ").append(a.taskEvents)
                .append(", \"noContextBlockedMs\": ").append(a.taskNanos / 1_000_000L)
                .append(", \"agentInternalEvents\": ").append(a.agentInternalEvents)
                .append(", \"agentInternalBlockedMs\": ").append(a.agentInternalNanos / 1_000_000L)
                .append(", \"agentInternalIdleEvents\": ").append(a.agentInternalIdleEvents)
                .append(", \"agentInternalIdleBlockedMs\": ").append(a.agentInternalIdleNanos / 1_000_000L)
                .append(", \"agentInternalContentionEvents\": ").append(a.agentInternalContentionEvents)
                .append(", \"agentInternalContentionBlockedMs\": ").append(a.agentInternalContentionNanos / 1_000_000L)
                .append(", \"totalBlockEvents\": ").append(a.attributedEvents + a.taskEvents + a.agentInternalEvents + a.unattributed.size())
                .append(", \"inScopeBlockEvents\": ").append(a.inScopeEvents)
                .append(", \"inScopeBlockedMs\": ").append(a.inScopeNanos / 1_000_000L)
                .append(", \"blockedMs\": ").append(a.attributedNanos / 1_000_000L)
                .append(", \"blockedMsPerRequestP95\": ").append(percentile(perRequestMs, 95))
                .append(", \"blockedMsPerRequestP99\": ").append(percentile(perRequestMs, 99))
                .append(", \"requestsAffected\": ").append(a.requests.size())
                .append(", \"starvationEpisodes\": ").append(a.episodes.size())
                .append(", \"starvationConfirmed\": ").append(countConfirmed(a.episodes))
                .append(", \"starvationCandidates\": ").append(a.episodes.size() - countConfirmed(a.episodes))
                .append(", \"partialTasks\": ").append(a.partialTasks)
                .append(", \"noRequestContextEvents\": ").append(a.noRequestContextEvents)
                .append(", \"noRequestContextBlockedMs\": ").append(a.noRequestContextNanos / 1_000_000L)
                .append(", \"requestContext\": ").append(jsonString(a.requestContext))
                .append(", \"unattributedEvents\": ").append(a.unattributed.size())
                .append(", \"unattributedMs\": ").append(a.unattributedNanos / 1_000_000L)
                .append(", \"parallelism\": ").append(a.info != null ? a.info.parallelism : 0)
                .append(", \"poolSize\": ").append(a.info != null ? a.info.poolSize : 0)
                .append("},\n");
        // descartes por bucket (aditivo, D-34): non-worker-thread nunca entra em unattributed
        sb.append("  \"discarded\": {\"belowThreshold\": ").append(a.discarded.getOrDefault("below-threshold", 0L))
                .append(", \"poolOutOfScope\": ").append(a.discarded.getOrDefault("pool-out-of-scope", 0L))
                .append(", \"outsideTask\": ").append(a.discarded.getOrDefault("outside-task", 0L))
                .append(", \"noSnapshot\": ").append(a.discarded.getOrDefault("no-snapshot", 0L))
                .append(", \"nonWorkerThread\": ").append(a.discarded.getOrDefault("non-worker-thread", 0L))
                .append(", \"idleWorker\": ").append(a.discarded.getOrDefault("idle-worker", 0L))
                .append(", \"endpointFiltered\": ").append(a.discarded.getOrDefault("endpoint-filtered", 0L))
                .append("},\n");
        // endpoints
        List<EndpointAgg> eps = new ArrayList<>(a.endpoints.values());
        eps.sort(Comparator.comparingLong((EndpointAgg x) -> x.blockedNanos).reversed().thenComparing(x -> x.endpoint));
        sb.append("  \"endpoints\": [\n");
        for (int i = 0; i < eps.size(); i++) {
            EndpointAgg e = eps.get(i);
            long maxReq = 0L;
            for (long v : e.perRequestNanos.values()) maxReq = Math.max(maxReq, v / 1_000_000L);
            sb.append("    {\"endpoint\": ").append(jsonString(e.endpoint))
                    .append(", \"events\": ").append(e.events)
                    .append(", \"blockedMs\": ").append(e.blockedNanos / 1_000_000L)
                    .append(", \"p95EventMs\": ").append(percentile(e.eventMs, 95))
                    .append(", \"maxRequestMs\": ").append(maxReq)
                    .append(", \"requestsAffected\": ").append(e.perRequestNanos.size())
                    .append(", \"confidence\": ").append(jsonString(e.confidence));
            if (CONFIDENCE_TASK.equals(e.confidence)) {
                sb.append(", \"taskThread\": ").append(jsonString(e.taskThread))
                        .append(", \"taskStartEpochMs\": ").append(e.taskStartEpochMs)
                        .append(", \"topFrame\": ").append(jsonTopFrame(e.topFrame))
                        .append(", \"callerFrame\": ").append(jsonTopFrame(e.callerFrame))
                        .append(", \"primitiveFrame\": ").append(jsonString(e.primitiveFrame));
            }
            sb.append(", \"stacks\": [");
            List<StackAgg> stacks = new ArrayList<>(e.stacks.values());
            stacks.sort(Comparator.comparingLong((StackAgg s) -> s.blockedNanos).reversed().thenComparing(s -> s.signature));
            int limit = Math.max(0, a.opts.top);
            for (int j = 0; j < Math.min(limit, stacks.size()); j++) {
                StackAgg s = stacks.get(j);
                if (j > 0) sb.append(", ");
                int frames = Math.min(s.frames.size(), Math.max(0, a.opts.maxStackFrames));
                sb.append("{\"signature\": ").append(jsonString(s.signature))
                        .append(", \"count\": ").append(s.count)
                        .append(", \"totalMs\": ").append(s.blockedNanos / 1_000_000L)
                        .append(", \"primitiveFrame\": ").append(jsonString(s.primitiveFrame))
                        .append(", \"confidence\": ").append(jsonString(s.confidence));
                if (CONFIDENCE_TASK.equals(s.confidence)) {
                    sb.append(", \"taskThread\": ").append(jsonString(s.taskThread))
                            .append(", \"taskStartEpochMs\": ").append(s.taskStartEpochMs)
                            .append(", \"topFrame\": ").append(jsonTopFrame(s.topFrame))
                            .append(", \"callerFrame\": ").append(jsonTopFrame(s.callerFrame));
                }
                sb.append(", \"frames\": [");
                for (int k = 0; k < frames; k++) {
                    if (k > 0) sb.append(", ");
                    sb.append(jsonString(s.frames.get(k)));
                }
                sb.append("], \"framesOmitted\": ").append(s.frames.size() - frames).append("}");
            }
            sb.append("] }");
            if (i + 1 < eps.size()) sb.append(",");
            sb.append("\n");
        }
        sb.append("  ],\n");
        // episodes
        sb.append("  \"episodes\": [");
        for (int i = 0; i < a.episodes.size(); i++) {
            StarvationEpisode e = a.episodes.get(i);
            if (i > 0) sb.append(", ");
            sb.append("{\"start\": \"").append(Instant.ofEpochMilli(e.startMs)).append("\"")
                    .append(", \"durationMs\": ").append(e.durationMs)
                    .append(", \"kind\": \"").append(kindName(e.kind)).append("\"")
                    .append(", \"peakQueued\": ").append(e.peakQueued)
                    .append(", \"parallelism\": ").append(e.parallelism)
                    .append(", \"poolSize\": ").append(e.poolSize)
                    .append(", \"activeAtPeak\": ").append(e.activeAtPeak)
                    .append(", \"runningAtPeak\": ").append(e.runningAtPeak)
                    .append(", \"stealDelta\": ").append(e.stealDelta)
                    .append(", \"partial\": ").append(e.partial)
                    .append(", \"confirmed\": ").append(e.confirmed)
                    .append(", \"blockedWorkers\": ").append(e.blockedWorkers)
                    .append(", \"requiredBlockedWorkers\": ").append(e.requiredBlockedWorkers)
                    .append(", \"blockedRatio\": ").append(String.format(Locale.ROOT, "%.4f", e.blockedRatio))
                    .append(", \"samples\": ").append(e.samples)
                    .append(", \"blockedSamples\": ").append(e.blockedSamples)
                    .append(", \"blockedThreadCount\": ").append(e.blockedThreadCount)
                    .append(", \"jfrSimultaneousWorkers\": ").append(e.jfrSimultaneousWorkers)
                    .append(", \"jfrSimultaneousMs\": ").append(e.jfrSimultaneousMs)
                    .append(", \"confirmationSource\": ").append(jsonString(e.confirmationSource))
                    .append(", \"requestContext\": ").append(jsonString(e.requestContext))
                    .append(", \"blockedStacks\": [");
            int stackCount = 0;
            if (e.blockedStacks != null && !e.blockedStacks.isEmpty()) {
                for (String line : e.blockedStacks.split("\\n")) {
                    if (line == null || line.trim().isEmpty()) {
                        continue;
                    }
                    if (stackCount > 0) sb.append(", ");
                    sb.append(jsonString(line.trim()));
                    stackCount++;
                }
            }
            sb.append("]}");
        }
        sb.append("],\n");
        // unattributed (nivel 3: confianca nenhuma)
        sb.append("  \"unattributed\": {\"events\": ").append(a.unattributed.size())
                .append(", \"ms\": ").append(a.unattributedNanos / 1_000_000L)
                .append(", \"confidence\": ").append(jsonString(CONFIDENCE_NONE))
                .append(", \"reasons\": {");
        boolean first = true;
        for (Map.Entry<String, Long> en : a.unattributedReasons.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(jsonString(jsonReasonKey(en.getKey()))).append(": ").append(en.getValue());
        }
        sb.append("}, \"stacks\": [");
        java.util.Map<String, long[]> unagg = new java.util.TreeMap<>();
        for (Block b : a.unattributed) {
            String sig = b.signature == null ? "<sem stack>" : b.signature;
            long[] acc = unagg.computeIfAbsent(sig, k -> new long[2]);
            acc[0]++;
            acc[1] += b.durationNanos / 1_000_000L;
        }
        java.util.List<java.util.Map.Entry<String, long[]>> unaggList = new java.util.ArrayList<>(unagg.entrySet());
        unaggList.sort((e1, e2) -> Long.compare(e2.getValue()[1], e1.getValue()[1]));
        for (int i = 0; i < unaggList.size(); i++) {
            java.util.Map.Entry<String, long[]> e = unaggList.get(i);
            if (i > 0) sb.append(", ");
            sb.append("{\"signature\": ").append(jsonString(e.getKey()))
                    .append(", \"count\": ").append(e.getValue()[0])
                    .append(", \"durationMs\": ").append(e.getValue()[1])
                    .append(", \"confidence\": ").append(jsonString(CONFIDENCE_NONE))
                    .append("}");
        }
        sb.append("]},\n");
        // requests (always present in JSON; empty unless --requests)
        sb.append("  \"requests\": [");
        if (a.opts.requests) {
            List<RequestAgg> reqs = new ArrayList<>(a.requests.values());
            reqs.sort(Comparator.comparingLong((RequestAgg r) -> r.blockedNanos).reversed().thenComparing(r -> r.requestId));
            for (int i = 0; i < reqs.size(); i++) {
                RequestAgg r = reqs.get(i);
                if (i > 0) sb.append(", ");
                sb.append("{\"requestId\": ").append(jsonString(r.requestId))
                        .append(", \"traceId\": ").append(jsonString(r.traceId))
                        .append(", \"endpoint\": ").append(jsonString(r.endpoint))
                        .append(", \"blockedMs\": ").append(r.blockedNanos / 1_000_000L)
                        .append(", \"events\": ").append(r.events).append("}");
            }
        }
        sb.append("]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String jsonTopFrame(TopFrame f) {
        if (f == null) {
            return "null";
        }
        return "{\"class\": " + jsonString(f.className)
                + ", \"method\": " + jsonString(f.method)
                + ", \"file\": " + jsonString(f.file)
                + ", \"line\": " + (f.line >= 0 ? f.line : "null") + "}";
    }

    private static String jsonReasonKey(String textKey) {
        return switch (textKey) {
            case "outside-task" -> "outsideTask";
            case "no-snapshot" -> "noSnapshot";
            default -> textKey;
        };
    }

    static String jsonString(String value) {
        return value == null ? "null" : "\"" + jsonEscape(value) + "\"";
    }

    static String jsonEscape(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
                }
            }
        }
        return sb.toString();
    }

    // ---- gate (doc 07 §2.4) ----

    static final class GateRule {
        final String metric;
        final long limit;
        GateRule(String metric, long limit) { this.metric = metric; this.limit = limit; }
    }

    static List<GateRule> parseGateRules(List<String> raw) {
        List<GateRule> rules = new ArrayList<>();
        for (String text : raw) {
            int gt = text.indexOf('>');
            int eq = text.indexOf('=');
            int cut = (gt >= 0 && (eq < 0 || gt < eq)) ? gt : eq;
            if (cut <= 0 || cut == text.length() - 1) {
                throw new IllegalArgumentException("regra invalida: " + text);
            }
            String metric = text.substring(0, cut).trim();
            long limit;
            try {
                limit = Long.parseLong(text.substring(cut + 1).trim());
            } catch (NumberFormatException nfe) {
                throw new IllegalArgumentException("regra invalida: " + text);
            }
            rules.add(new GateRule(metric, limit));
        }
        return rules;
    }

    /** Gate degradado: atribuicao desligada com eventos de bloqueio reais presentes. */
    static boolean gateDegraded(Analysis a) {
        return a != null && a.info != null && "off".equals(a.info.taskEventMode)
                && a.unattributed != null && !a.unattributed.isEmpty();
    }

    static String gateDegradedReason(Analysis a) {
        int count = a != null && a.unattributed != null ? a.unattributed.size() : 0;
        return "task.eventMode=off com " + count
                + " eventos de bloqueio sem CpDTaskExec; atribuicao desligada, gate falha por seguranca";
    }

    static String renderGate(Analysis a, List<GateRule> rules) {
        StringBuilder sb = new StringBuilder();
        boolean anyFail = false;
        for (GateRule rule : rules) {
            long value = gateMetric(a, rule.metric);
            boolean fail = value > rule.limit;
            if (fail) anyFail = true;
            sb.append(gateLine(a, rule, value, fail));
        }
        sb.append(anyFail ? "gate: FAIL\n" : "gate: PASS\n");
        return sb.toString();
    }

    /** Linha do gate; para blockedEvents explicita quantos eventos sao nivel 2 (sem contexto). */
    static String gateLine(Analysis a, GateRule rule, long value, boolean fail) {
        StringBuilder sb = new StringBuilder();
        sb.append(fail ? "FAIL" : "PASS").append("  ").append(rule.metric)
                .append(": ").append(value).append(" (limite ").append(rule.limit).append(")");
        if ("blockedEvents".equals(rule.metric) && a.taskEvents > 0L) {
            sb.append(" [").append(a.taskEvents).append(" sem contexto]");
        }
        if ("starvationConfirmed".equals(rule.metric) && value > 0L) {
            sb.append(" [");
            int n = 0;
            for (StarvationEpisode e : a.episodes) {
                if (!e.confirmed) {
                    continue;
                }
                if (n++ > 0) sb.append("; ");
                sb.append(kindName(e.kind)).append(' ').append(e.durationMs).append(" ms, workers ")
                        .append(e.effectiveBlockedWorkers()).append('/').append(e.requiredBlockedWorkers)
                        .append(" (fonte ").append(e.confirmationSource);
                if ("none".equals(e.requestContext)) {
                    sb.append(", sem request context");
                }
                sb.append(")");
            }
            sb.append("]");
        }
        sb.append("\n");
        return sb.toString();
    }

    static long gateMetric(Analysis a, String metric) {
        return switch (metric) {
            case "blockedMsPerRequestP95" -> {
                List<Long> values = new ArrayList<>();
                for (RequestAgg r : a.requests.values()) values.add(r.blockedNanos / 1_000_000L);
                yield percentile(values, 95);
            }
            case "maxBlockedMsPerRequest" -> {
                long max = 0L;
                for (RequestAgg r : a.requests.values()) max = Math.max(max, r.blockedNanos / 1_000_000L);
                yield max;
            }
            case "blockedMs" -> a.attributedNanos / 1_000_000L;
            // Gate: nivel 1 (contexto) + nivel 2 (tarefa+stack). Bloqueio sem contexto continua sendo bloqueio no pool.
            case "blockedEvents" -> a.attributedEvents + a.taskEvents;
            case "requestsAffected" -> a.requests.size();
            case "starvationEpisodes" -> a.episodes.size();
            case "starvationConfirmed" -> countConfirmed(a.episodes);
            case "unattributedMs" -> a.unattributedNanos / 1_000_000L;
            default -> throw new IllegalArgumentException("metrica desconhecida: " + metric);
        };
    }

    private static List<String> observations(AgentInfo info, long thresholdMs, String poolScope,
                                            Map<String, Long> discarded, long attributedEvents, long taskEvents,
                                            long agentInternalEvents, long agentInternalIdleEvents,
                                            long agentInternalContentionEvents, long unattributedCount,
                                            boolean hasTaskStarts) {
        List<String> out = new ArrayList<>();
        if (agentInternalEvents > 0L) {
            out.add(agentInternalEvents + " eventos internos do agente (threads do proprio agente; ociosos/sleep periodico="
                    + agentInternalIdleEvents + ", contencao real=" + agentInternalContentionEvents
                    + ") contados no RESUMO e fora do gate");
        }
        if (taskEvents > 0L) {
            out.add(taskEvents + " eventos sem contexto atribuidos por tarefa+stack ao endpoint <sem-contexto> (configure MDC/OTel para atribuir a endpoints reais)");
        }
        if (info == null) {
            out.add("sem CpDAgentInfo (dump sem agente); threshold=" + thresholdMs + " ms, poolScope=" + poolScope);
            return out;
        }
        if (info.mode != null && info.mode.startsWith("MAP")) {
            out.add("mode=MAP (attach): atribuicao por intervalo via TaskContextMap");
        }
        if ("all".equals(info.taskEventMode)) {
            out.add("task.eventMode=all: alto volume de CpDTaskExec");
        }
        if (info.parallelism == 1) {
            out.add("parallelism=1: commonPool sem workers extras nao paraleliza streams");
        }
        if ("off".equals(info.propagate)) {
            out.add("propagate=off: sem snapshot na borda, atribuicao depende de MDC/system properties");
        }
        long outsideTask = discarded == null ? 0L : discarded.getOrDefault("outside-task", 0L);
        if (outsideTask >= 10L && attributedEvents == 0L) {
            out.add(outsideTask + " eventos sem tarefa correspondente (inicio da janela ou trabalho anterior ao attach/instrumentacao)");
        } else if (outsideTask >= 10L) {
            out.add(outsideTask + " eventos fora de tarefa (sem CpDTaskExec cobrindo o intervalo)");
        }
        // Com CpDTaskStart presente o CpDTaskExec e emitido para TODA tarefa rastreada
        // (startEnabled), mesmo em sample/off: os avisos de amostragem nao se aplicam.
        if (hasTaskStarts) {
            out.add("CpDTaskStart presente: CpDTaskExec emitido para toda tarefa rastreada e tarefas sem exec viraram parciais");
        }
        if (!hasTaskStarts) {
            if ("sample".equals(info.taskEventMode) || "off".equals(info.taskEventMode)) {
                out.add("amostragem de CpDTaskExec pode omitir tarefas < " + info.taskMinDurationMs + " ms");
            }
            if ("sample".equals(info.taskEventMode) && info.taskMinDurationMs > info.blockThresholdMs) {
                out.add("task.minDuration=" + info.taskMinDurationMs + " ms maior que block.threshold="
                        + info.blockThresholdMs + " ms: tarefas curtas com bloqueio reportavel podem nao ter CpDTaskExec; configure task.minDuration <= block.threshold");
            }
            if ("off".equals(info.taskEventMode) && unattributedCount > 0L) {
                out.add("task.eventMode=off: nenhum CpDTaskExec foi emitido e " + unattributedCount
                        + " eventos de bloqueio ficaram sem tarefa; a atribuicao esta desligada e o gate com --fail-over falha por seguranca");
            }
        }
        return out;
    }

    private static String topSignature(EndpointAgg agg) {
        StackAgg best = null;
        for (StackAgg s : agg.stacks.values()) {
            if (best == null || s.blockedNanos > best.blockedNanos
                    || (s.blockedNanos == best.blockedNanos && s.signature.compareTo(best.signature) < 0)) {
                best = s;
            }
        }
        return best == null ? "" : best.signature;
    }

    private static long percentile(List<Long> values, int percent) {
        if (values == null || values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
        int index = Math.max(0, Math.min(sorted.size() - 1, rank - 1));
        return sorted.get(index);
    }

    private static String pad(String value, int width) {
        if (value.length() >= width) {
            return value;
        }
        return value + " ".repeat(width - value.length());
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private static String formatEpochMs(long epochMs) {
        return formatInstant(Instant.ofEpochMilli(epochMs));
    }

    private static final DateTimeFormatter TIME_OF_DAY =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private static String timeOfDay(long epochMs) {
        return TIME_OF_DAY.format(Instant.ofEpochMilli(epochMs));
    }

    private static String formatInstant(Instant instant) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault()).format(instant);
    }
}

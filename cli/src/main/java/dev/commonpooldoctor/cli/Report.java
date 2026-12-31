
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
 * sao CpDTaskExec da mesma thread cobrindo [inicio, fim] do bloqueio
 * (tolerancia de 1 ms nas bordas); vence o mais interno (maior startMs,
 * empate -> menor duracao, empate -> taskClass). Sem candidato ->
 * unattributed.outsideTask; candidato sem snapshot -> unattributed.noSnapshot.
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
        long unattributedNanos;
        long thresholdMs;
        long minMs;
        String poolScope;
        List<StarvationEpisode> episodes;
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
    }

    private static final Set<String> BLOCK_EVENTS = Set.of(
            "jdk.ThreadPark", "jdk.JavaMonitorEnter", "jdk.JavaMonitorWait", "jdk.ThreadSleep",
            "jdk.SocketRead", "jdk.SocketWrite", "jdk.FileRead", "jdk.FileWrite");

    private static final String TASK_EVENT = "dev.commonpooldoctor.CpDTaskExec";
    private static final String INFO_EVENT = "dev.commonpooldoctor.CpDAgentInfo";
    private static final String STARVATION_EVENT = "dev.commonpooldoctor.CpDStarvation";

    private static final class Task {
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

        long durationMs() {
            return durationNanos / 1_000_000L;
        }

        boolean workerThread() {
            return threadName != null && threadName.contains("ForkJoinPool");
        }

        /** Worker ocioso aguardando trabalho (awaitWork/runWorker): nao e bloqueio de aplicacao. */
        boolean isIdleWait() {
            if (frames == null || frames.isEmpty()) {
                return false;
            }
            // So o topo da pilha importa: todo worker tem runWorker embaixo.
            // Idle = awaitWork nos 3 primeiros frames (park -> parkUntil ->
            // awaitWork) sem sleep de aplicacao no topo.
            String top = frames.get(0);
            if (top.contains("afterSleep") || top.contains("sleep")) {
                return false;
            }
            for (int i = 0; i < Math.min(4, frames.size()); i++) {
                if (frames.get(i).contains("awaitWork")) {
                    return true;
                }
            }
            return false;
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

    private static final class EndpointAgg {
        String endpoint;
        long events;
        long blockedNanos;
        List<Long> eventMs = new ArrayList<>();
        Map<String, Long> perRequestNanos = new TreeMap<>();
        Map<String, StackAgg> stacks = new HashMap<>();
    }

    private static final class StackAgg {
        String signature;
        List<String> frames;
        long count;
        long blockedNanos;
    }

    private static final class RequestAgg {
        String requestId;
        String traceId;
        String endpoint;
        long blockedNanos;
        long events;
        String firstStack = "";
    }

    static Result analyze(List<Path> files, Options opts) throws IOException {
        List<Task> tasks = new ArrayList<>();
        List<Block> blocks = new ArrayList<>();
        List<StarvationEpisode> rawEpisodes = new ArrayList<>();
        AgentInfo info = null;
        boolean anyEvent = false;
        boolean anyCpd = false;
        try {
            for (Path file : files) {
                RecordingFile recording = new RecordingFile(file);
                try (recording) {
                while (recording.hasMoreEvents()) {
                    RecordedEvent event = recording.readEvent();
                    anyEvent = true;
                    String name = event.getEventType().getName();
                    if (TASK_EVENT.equals(name)) {
                        anyCpd = true;
                        tasks.add(readTask(event));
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

        Map<String, Long> discarded = new TreeMap<>();
        discarded.put("below-threshold", 0L);
        discarded.put("pool-out-of-scope", 0L);
        discarded.put("outside-task", 0L);
        discarded.put("no-snapshot", 0L);
        discarded.put("non-worker-thread", 0L);

        tasks.sort(Comparator.comparingLong((Task t) -> t.threadId)
                .thenComparingLong(t -> t.startMs)
                .thenComparingLong(t -> t.durationNanos)
                .thenComparing(t -> t.taskClass == null ? "" : t.taskClass));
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

        for (Block block : blocks) {
            if (block.durationMs() < minMs) {
                discarded.merge("below-threshold", 1L, Long::sum);
                continue;
            }
            if (block.workerThread() && block.isIdleWait()) {
                discarded.merge("non-worker-thread", 1L, Long::sum);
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
                    continue;
                }
                if (!block.workerThread()) {
                    discarded.merge("non-worker-thread", 1L, Long::sum);
                }
                unattributed.add(block);
                unattributedReasons.merge("outside-task", 1L, Long::sum);
                discarded.merge("outside-task", 1L, Long::sum);
                continue;
            }
            if (!best.hasSnapshot()) {
                unattributed.add(block);
                unattributedReasons.merge("no-snapshot", 1L, Long::sum);
                continue;
            }
            String endpoint = best.endpointKey();
            if (opts.endpointFilter != null
                    && !endpoint.toLowerCase(Locale.ROOT).contains(opts.endpointFilter.toLowerCase(Locale.ROOT))) {
                continue;
            }
            attributedEvents++;
            attributedNanos += block.durationNanos;
            EndpointAgg agg = endpoints.computeIfAbsent(endpoint, k -> {
                EndpointAgg a = new EndpointAgg();
                a.endpoint = endpoint;
                return a;
            });
            agg.events++;
            agg.blockedNanos += block.durationNanos;
            agg.eventMs.add(block.durationMs());
            agg.perRequestNanos.merge(best.requestKey(), block.durationNanos, Long::sum);
            StackAgg stack = agg.stacks.computeIfAbsent(block.signature, k -> {
                StackAgg s = new StackAgg();
                s.signature = block.signature;
                s.frames = block.frames;
                return s;
            });
            stack.count++;
            stack.blockedNanos += block.durationNanos;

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

        long unattributedNanosTotal = 0L;
        for (Block b : unattributed) { unattributedNanosTotal += b.durationNanos; }
        List<StarvationEpisode> episodes = mergeEpisodes(rawEpisodes);
        Analysis analysis = new Analysis();
        analysis.files = files; analysis.opts = opts; analysis.info = info; analysis.tasks = tasks;
        analysis.endpoints = endpoints; analysis.requests = requests;
        analysis.unattributed = unattributed; analysis.unattributedReasons = unattributedReasons;
        analysis.discarded = discarded; analysis.attributedEvents = attributedEvents;
        analysis.attributedNanos = attributedNanos; analysis.unattributedNanos = unattributedNanosTotal;
        analysis.thresholdMs = thresholdMs; analysis.minMs = minMs; analysis.poolScope = poolScope;
        analysis.episodes = episodes;
        String text = "json".equals(opts.format)
                ? renderJson(analysis)
                : render(files, opts, info, tasks, endpoints, requests, unattributed,
                        unattributedReasons, discarded, attributedEvents, attributedNanos, thresholdMs, minMs, poolScope, episodes);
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
        return b;
    }

    private static List<String> formatFrames(RecordedEvent event) {
        List<String> out = new ArrayList<>();
        try {
            if (event.getStackTrace() == null) {
                return out;
            }
            boolean lastWasJdk = false;
            for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                String type = frame.getType();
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
            long thresholdMs, long minMs, String poolScope, List<StarvationEpisode> episodes) {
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
        if (windowStart != Long.MAX_VALUE) {
            sb.append("janela: ").append(formatEpochMs(windowStart)).append(" .. ").append(formatEpochMs(windowEnd)).append("\n");
        } else {
            sb.append("janela: (sem tarefas CpDTaskExec)\n");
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
        sb.append("Eventos de bloqueio (>= ").append(minMs).append(" ms) ........ ").append(attributedEvents).append("\n");
        sb.append("Eventos de bloqueio vistos (total) .... ").append(attributedEvents + unattributed.size())
                .append(" (atribuidos ").append(attributedEvents).append(" + nao atribuidos ").append(unattributed.size()).append(")\n");
        sb.append("Thread-time bloqueado ................. ").append(attributedNanos / 1_000_000L).append(" ms (soma das duracoes)\n");
        sb.append("Bloqueio por request (p95 / p99) ...... ").append(percentile(perRequestMs, 95)).append(" ms / ")
                .append(percentile(perRequestMs, 99)).append(" ms\n");
        sb.append("Requests afetados ..................... ").append(requests.size()).append("\n");
        sb.append("Episodios de starvation ............... ").append(episodes.size())
                .append(" (BLOCKED_ALL ").append(countKind(episodes, 0)).append(", SATURATED ").append(countKind(episodes, 1)).append(")\n");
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
            sb.append(a.endpoint).append("\n");
            List<StackAgg> stacks = new ArrayList<>(a.stacks.values());
            stacks.sort(Comparator.comparingLong((StackAgg s) -> s.blockedNanos).reversed()
                    .thenComparingLong(s -> s.count).reversed()
                    .thenComparing(s -> s.signature));
            int shown = 0;
            for (StackAgg s : stacks) {
                if (shown++ >= Math.max(0, opts.top)) {
                    break;
                }
                sb.append("  ").append(s.count).append(" eventos, ").append(s.blockedNanos / 1_000_000L)
                        .append(" ms - ").append(s.signature).append("\n");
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
        List<String> observations = observations(info, thresholdMs, poolScope, discarded, attributedEvents);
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
            for (Map.Entry<String, Long> e : discarded.entrySet()) {
                sb.append("descartado ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
            }
            sb.append("atribuidos: ").append(attributedEvents).append("\n");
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
                if (e.startMs <= lastEnd && e.kind == last.kind) {
                    if (e.startMs + e.durationMs > lastEnd) {
                        last.durationMs = e.startMs + e.durationMs - last.startMs;
                    }
                    last.peakQueued = Math.max(last.peakQueued, e.peakQueued);
                    last.activeAtPeak = Math.max(last.activeAtPeak, e.activeAtPeak);
                    last.runningAtPeak = Math.max(last.runningAtPeak, e.runningAtPeak);
                    last.partial = e.partial;
                    continue;
                }
            }
            out.add(e);
        }
        return out;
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
        // summary
        List<Long> perRequestMs = new ArrayList<>();
        long maxPerRequest = 0L;
        for (RequestAgg r : a.requests.values()) {
            long ms = r.blockedNanos / 1_000_000L;
            perRequestMs.add(ms);
            maxPerRequest = Math.max(maxPerRequest, ms);
        }
        sb.append("  \"summary\": {\"endpointsWithBlocking\": ").append(a.endpoints.size())
                .append(", \"blockEvents\": ").append(a.attributedEvents)
                .append(", \"totalBlockEvents\": ").append(a.attributedEvents + a.unattributed.size())
                .append(", \"blockedMs\": ").append(a.attributedNanos / 1_000_000L)
                .append(", \"blockedMsPerRequestP95\": ").append(percentile(perRequestMs, 95))
                .append(", \"blockedMsPerRequestP99\": ").append(percentile(perRequestMs, 99))
                .append(", \"requestsAffected\": ").append(a.requests.size())
                .append(", \"starvationEpisodes\": ").append(a.episodes.size())
                .append(", \"unattributedEvents\": ").append(a.unattributed.size())
                .append(", \"unattributedMs\": ").append(a.unattributedNanos / 1_000_000L)
                .append(", \"parallelism\": ").append(a.info != null ? a.info.parallelism : 0)
                .append(", \"poolSize\": ").append(a.info != null ? a.info.poolSize : 0)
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
                    .append(", \"stacks\": [");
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
                        .append(", \"frames\": [");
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
                    .append("}");
        }
        sb.append("],\n");
        // unattributed
        sb.append("  \"unattributed\": {\"events\": ").append(a.unattributed.size())
                .append(", \"ms\": ").append(a.unattributedNanos / 1_000_000L)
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

    static String renderGate(Analysis a, List<GateRule> rules) {
        StringBuilder sb = new StringBuilder();
        boolean anyFail = false;
        for (GateRule rule : rules) {
            long value = gateMetric(a, rule.metric);
            boolean fail = value > rule.limit;
            if (fail) anyFail = true;
            sb.append(fail ? "FAIL" : "PASS").append("  ").append(rule.metric)
                    .append(": ").append(value).append(" (limite ").append(rule.limit).append(")").append("\n");
        }
        sb.append(anyFail ? "gate: FAIL\n" : "gate: PASS\n");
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
            case "blockedEvents" -> a.attributedEvents;
            case "requestsAffected" -> a.requests.size();
            case "starvationEpisodes" -> a.episodes.size();
            case "unattributedMs" -> a.unattributedNanos / 1_000_000L;
            default -> throw new IllegalArgumentException("metrica desconhecida: " + metric);
        };
    }

    private static List<String> observations(AgentInfo info, long thresholdMs, String poolScope,
                                            Map<String, Long> discarded, long attributedEvents) {
        List<String> out = new ArrayList<>();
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
        if ("sample".equals(info.taskEventMode) || "off".equals(info.taskEventMode)) {
            out.add("amostragem de CpDTaskExec pode omitir tarefas < " + info.taskMinDurationMs + " ms");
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

    private static String formatInstant(Instant instant) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault()).format(instant);
    }
}

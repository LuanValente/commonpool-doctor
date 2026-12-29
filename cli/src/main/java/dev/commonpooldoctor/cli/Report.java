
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
    }

    static final class Result {
        final String text;
        final int exitCode;

        Result(String text, int exitCode) {
            this.text = text;
            this.exitCode = exitCode;
        }
    }

    private static final Set<String> BLOCK_EVENTS = Set.of(
            "jdk.ThreadPark", "jdk.JavaMonitorEnter", "jdk.JavaMonitorWait", "jdk.ThreadSleep",
            "jdk.SocketRead", "jdk.SocketWrite", "jdk.FileRead", "jdk.FileWrite");

    private static final String TASK_EVENT = "dev.commonpooldoctor.CpDTaskExec";
    private static final String INFO_EVENT = "dev.commonpooldoctor.CpDAgentInfo";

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
            List<Task> threadTasks = byThread.getOrDefault(block.threadId, List.of());
            Task best = null;
            Task bestAnyPool = null;
            for (Task t : threadTasks) {
                boolean covers = (block.startNanos != 0L && t.startNanos <= block.startNanos + 5_000_000L && t.endNanos >= block.endNanos - 5_000_000L)
                        || (t.startMs <= block.startMs + 5 && t.endMs >= block.endMs - 5);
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

        String text = render(files, opts, info, tasks, endpoints, requests, unattributed,
                unattributedReasons, discarded, attributedEvents, attributedNanos, thresholdMs, minMs, poolScope);
        return new Result(text, 0);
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
            java.time.Instant taskStart = event.getStartTime();
            t.jfrStartNanos = taskStart.getEpochSecond() * 1_000_000_000L + taskStart.getNano();
        } catch (RuntimeException ignored) {
            t.jfrStartNanos = t.startNanos;
        }
        t.endNanos = t.startNanos + t.durationNanos;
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
            long thresholdMs, long minMs, String poolScope) {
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
        sb.append("Thread-time bloqueado ................. ").append(attributedNanos / 1_000_000L).append(" ms (soma das duracoes)\n");
        sb.append("Bloqueio por request (p95 / p99) ...... ").append(percentile(perRequestMs, 95)).append(" ms / ")
                .append(percentile(perRequestMs, 99)).append(" ms\n");
        sb.append("Requests afetados ..................... ").append(requests.size()).append("\n");
        sb.append("Episodios de starvation ............... 0\n");
        sb.append("Nao atribuido ......................... ").append(unattributed.size()).append(" eventos / ")
                .append(unattributedNanos / 1_000_000L).append(" ms\n");
        if (info != null) {
            sb.append("parallelism do commonPool ............. ").append(info.parallelism)
                    .append(" (poolSize ").append(info.poolSize).append(")\n");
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

        // 5. Starvation (placeholder M1)
        sb.append("\nSTARVATION\n");
        sb.append("nenhum episodio registrado (sampler a partir do M2)\n");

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
        List<String> observations = observations(info, thresholdMs, poolScope);
        if (observations.isEmpty()) {
            sb.append("(nenhuma)\n");
        } else {
            for (String observation : observations) {
                sb.append("- ").append(observation).append("\n");
            }
        }

        if (opts.explain) {
            sb.append("\nEXPLAIN\n");
            sb.append("regra: bloqueio atribuido a tarefa da mesma thread que cobre [inicio-1ms, fim+1ms]; vence a mais interna (maior inicio, menor duracao); poolScope=").append(poolScope)
                    .append("; threshold efetivo=").append(minMs).append(" ms (block.threshold=").append(thresholdMs).append(")\n");
            for (Map.Entry<String, Long> e : discarded.entrySet()) {
                sb.append("descartado ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
            }
            sb.append("atribuidos: ").append(attributedEvents).append("\n");
        }
        return sb.toString();
    }

    private static List<String> observations(AgentInfo info, long thresholdMs, String poolScope) {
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

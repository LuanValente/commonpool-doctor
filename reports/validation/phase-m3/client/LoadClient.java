import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cliente de carga do harness phase-m3.
 * uso: java LoadClient <baseUrl> <prefix> <total> <concurrency> <kind> <n> <blockMs> [outCsv] [sequential=false]
 * Dispara requisicoes /orders/repair com X-Request-Id distintos, registra
 * inicio/fim/latencia e o resumo HARNESS de MDC devolvido no JSON.
 */
public class LoadClient {
    private static final Pattern NUM = Pattern.compile("\"(mdcOk|mdcEmpty|mdcMismatch|otelOk|otelEmpty|otelMismatch|errors|durationMs)\"\\s*:\\s*(\\d+)");
    private static final Pattern STR = Pattern.compile("\"afterJoin\"\\s*:\\s*\"([^\"]*)\"");

    public static void main(String[] args) throws Exception {
        String baseUrl = args[0];
        String prefix = args[1];
        int total = Integer.parseInt(args[2]);
        int concurrency = Integer.parseInt(args[3]);
        String kind = args[4];
        int n = Integer.parseInt(args[5]);
        long blockMs = Long.parseLong(args[6]);
        String outCsv = args.length > 7 ? args[7] : null;
        boolean sequential = args.length > 8 && Boolean.parseBoolean(args[8]);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        String url = "jenkins".equals(kind)
                ? baseUrl + "/probes/run?n=" + n + "&blockMs=" + blockMs
                : baseUrl + "/orders/repair?kind=" + kind + "&n=" + n + "&blockMs=" + blockMs;

        AtomicInteger next = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(sequential ? 1 : Math.max(1, concurrency));
        long t0 = System.currentTimeMillis();
        List<Future<String>> futures = new ArrayList<>();
        for (int w = 0; w < (sequential ? 1 : Math.max(1, concurrency)); w++) {
            futures.add(pool.submit(() -> {
                StringBuilder sb = new StringBuilder();
                if (sequential) {
                    for (int i = 0; i < total; i++) {
                        sb.append(call(client, url, prefix + "-" + i, i, t0)).append('\n');
                    }
                    return sb.toString();
                }
                int i;
                while ((i = next.getAndIncrement()) < total) {
                    sb.append(call(client, url, prefix + "-" + i, i, t0)).append('\n');
                }
                return sb.toString();
            }));
        }
        StringBuilder all = new StringBuilder("requestId,seq,startMs,latencyMs,status,durationMs,mdcOk,mdcEmpty,mdcMismatch,errors,afterJoin,otelOk,otelEmpty,otelMismatch\n");
        List<Long> latencies = new ArrayList<>();
        for (Future<String> f : futures) {
            String chunk = f.get();
            all.append(chunk);
            for (String line : chunk.split("\n")) {
                if (line.isBlank()) continue;
                String[] p = line.split(",", -1);
                if (p.length > 3) {
                    try { latencies.add(Long.parseLong(p[3])); } catch (Exception ignored) {}
                }
            }
        }
        pool.shutdownNow();
        latencies.sort(Long::compare);
        long totalMs = System.currentTimeMillis() - t0;
        System.out.printf("LOAD total=%d kind=%s n=%d blockMs=%d concurrency=%d sequential=%s wallMs=%d p50=%d p95=%d max=%d%n",
                total, kind, n, blockMs, concurrency, sequential, totalMs,
                pct(latencies, 50), pct(latencies, 95), latencies.isEmpty() ? 0 : latencies.get(latencies.size() - 1));
        if (outCsv != null) {
            Files.writeString(Path.of(outCsv), all.toString(), StandardCharsets.UTF_8);
            System.out.println("LOAD csv=" + outCsv);
        }
        // resumo de MDC vindo das respostas
        long ok = 0, empty = 0, mismatch = 0, afterBad = 0;
        long otelOk = 0, otelEmpty = 0, otelMismatch = 0;
        for (String line : all.toString().split("\n")) {
            if (line.startsWith("requestId")) continue;
            String[] p = line.split(",", -1);
            if (p.length < 10) continue;
            ok += Long.parseLong(p[6]);
            empty += Long.parseLong(p[7]);
            mismatch += Long.parseLong(p[8]);
            String expected = p[0];
            if (!expected.equals(p[10])) afterBad++;
            if (p.length >= 14) {
                otelOk += Long.parseLong(p[11]);
                otelEmpty += Long.parseLong(p[12]);
                otelMismatch += Long.parseLong(p[13]);
            }
        }
        System.out.printf("LOAD_MDC ok=%d empty=%d mismatch=%d afterJoinMismatch=%d%n", ok, empty, mismatch, afterBad);
        System.out.printf("LOAD_OTEL ok=%d empty=%d mismatch=%d%n", otelOk, otelEmpty, otelMismatch);
    }

    private static String call(HttpClient client, String url, String requestId, int seq, long t0) {
        long start = System.currentTimeMillis() - t0;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofMinutes(3))
                    .header("X-Request-Id", requestId)
                    .GET().build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            long lat = System.currentTimeMillis() - t0 - start;
            String body = resp.body();
            long dur = num(body, "durationMs");
            long ok = num(body, "mdcOk");
            long empty = num(body, "mdcEmpty");
            long mismatch = num(body, "mdcMismatch");
            long errors = num(body, "errors");
            String after = str(body, "afterJoin");
            long otelOk = num(body, "otelOk");
            long otelEmpty = num(body, "otelEmpty");
            long otelMismatch = num(body, "otelMismatch");
            return requestId + "," + seq + "," + start + "," + lat + "," + resp.statusCode()
                    + "," + dur + "," + ok + "," + empty + "," + mismatch + "," + errors + "," + after
                    + "," + otelOk + "," + otelEmpty + "," + otelMismatch;
        } catch (Exception e) {
            long lat = System.currentTimeMillis() - t0 - start;
            return requestId + "," + seq + "," + start + "," + lat + ",ERR,0,0,0,0,1,,0,0,0";
        }
    }

    private static long num(String body, String field) {
        Matcher m = NUM.matcher(body);
        while (m.find()) {
            if (m.group(1).equals(field)) return Long.parseLong(m.group(2));
        }
        return 0;
    }

    private static String str(String body, String field) {
        Matcher m = STR.matcher(body);
        if (m.find()) return m.group(1);
        return "";
    }

    private static long pct(List<Long> sorted, int p) {
        if (sorted.isEmpty()) return 0;
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sorted.size()) idx = sorted.size() - 1;
        return sorted.get(idx);
    }
}

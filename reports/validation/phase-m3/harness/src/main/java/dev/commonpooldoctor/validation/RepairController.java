package dev.commonpooldoctor.validation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * App de validacao real (Spring Boot + Tomcat + SLF4J/MDC) com:
 * - /orders/repair: chamada sequencial de controle + parallelStream que bloqueia
 *   no kind pedido (sleep | ratelimit | http | socket | lock | cpu);
 * - /health: rapido, para medir impacto colateral no JVM;
 * - /admin/exit: encerra a JVM de forma limpa (shutdown hook do agente grava o JFR).
 */
@RestController
public class RepairController {
    private static final Logger log = LoggerFactory.getLogger(RepairController.class);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "UP");
        m.put("ts", System.currentTimeMillis());
        return m;
    }

    @GetMapping("/admin/exit")
    public String exit() {
        new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
            }
            System.exit(0);
        }, "harness-exit").start();
        return "bye";
    }

    @GetMapping("/orders/repair")
    public Map<String, Object> repair(
            @RequestParam(defaultValue = "sleep") String kind,
            @RequestParam(defaultValue = "8") int n,
            @RequestParam(defaultValue = "100") long blockMs,
            @RequestParam(defaultValue = "false") boolean taskLogs,
            @RequestHeader(value = "X-Request-Id", required = false) String headerReqId) throws Exception {
        String requestId = (headerReqId == null || headerReqId.isBlank())
                ? "gen-" + UUID.randomUUID() : headerReqId;
        MDC.put("requestId", requestId);
        MDC.put("endpoint", "GET /orders/repair");
        long t0 = System.nanoTime();
        String parentTrace = OtelProbe.currentTraceId();
        log.info("repair start kind={} n={} blockMs={} trace={}", kind, n, blockMs, parentTrace);

        // chamada sequencial de controle no mesmo endpoint
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        final AtomicInteger ok = new AtomicInteger();
        final AtomicInteger empty = new AtomicInteger();
        final AtomicInteger mismatch = new AtomicInteger();
        final AtomicInteger errors = new AtomicInteger();
        final AtomicInteger otelOk = new AtomicInteger();
        final AtomicInteger otelEmpty = new AtomicInteger();
        final AtomicInteger otelMismatch = new AtomicInteger();

        if ("lock".equals(kind)) {
            LockScenario.startHolder(blockMs);
        }
        IntStream.range(0, Math.max(0, n)).parallel().forEach(i -> {
            String current = MDC.get("requestId");
            if (current == null) {
                empty.incrementAndGet();
            } else if (current.equals(requestId)) {
                ok.incrementAndGet();
            } else {
                mismatch.incrementAndGet();
            }
            String taskTrace = OtelProbe.currentTraceId();
            if (taskTrace == null) {
                otelEmpty.incrementAndGet();
            } else if (parentTrace != null && taskTrace.equals(parentTrace)) {
                otelOk.incrementAndGet();
            } else {
                otelMismatch.incrementAndGet();
            }
            if (taskLogs && (i == 0 || i % 7 == 0)) {
                log.info("task i={} requestId={}", i, current);
            }
            try {
                doBlocking(kind, blockMs);
            } catch (Throwable t) {
                errors.incrementAndGet();
            }
        });
        if ("lock".equals(kind)) {
            LockScenario.awaitDone();
        }
        String afterJoin = MDC.get("requestId");
        long durationMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("HARNESS_MDC requestId=%s kind=%s n=%d blockMs=%d ok=%d empty=%d mismatch=%d errors=%d afterJoin=%s durationMs=%d%n",
                requestId, kind, n, blockMs, ok.get(), empty.get(), mismatch.get(), errors.get(), afterJoin, durationMs);
        System.out.printf("HARNESS_OTEL requestId=%s parent=%s ok=%d empty=%d mismatch=%d%n",
                requestId, parentTrace, otelOk.get(), otelEmpty.get(), otelMismatch.get());
        System.out.flush();
        log.info("repair done kind={} durationMs={}", kind, durationMs);
        MDC.clear();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", requestId);
        m.put("kind", kind);
        m.put("n", n);
        m.put("blockMs", blockMs);
        m.put("durationMs", durationMs);
        m.put("mdcOk", ok.get());
        m.put("mdcEmpty", empty.get());
        m.put("mdcMismatch", mismatch.get());
        m.put("errors", errors.get());
        m.put("afterJoin", afterJoin);
        m.put("otelParent", parentTrace);
        m.put("otelOk", otelOk.get());
        m.put("otelEmpty", otelEmpty.get());
        m.put("otelMismatch", otelMismatch.get());
        return m;
    }

    /**
     * Replay falso do caso jenkins-infra/plugin-health-scoring#939: ProbeEngine
     * paralelo no commonPool + GitHubRateLimitHandler.WAIT dormindo na thread
     * worker. Endpoint separado para o cenario Jenkins nao se confundir com
     * /orders/repair.
     */
    @GetMapping("/probes/run")
    public Map<String, Object> probes(
            @RequestParam(defaultValue = "56") int n,
            @RequestParam(defaultValue = "4000") long blockMs,
            @RequestHeader(value = "X-Request-Id", required = false) String headerReqId) {
        String requestId = (headerReqId == null || headerReqId.isBlank())
                ? "probe-" + UUID.randomUUID() : headerReqId;
        MDC.put("requestId", requestId);
        MDC.put("endpoint", "GET /probes/run");
        long t0 = System.nanoTime();
        log.info("probe run start n={} blockMs={}", n, blockMs);

        final AtomicInteger ok = new AtomicInteger();
        final AtomicInteger empty = new AtomicInteger();
        final AtomicInteger mismatch = new AtomicInteger();
        ProbeEngine.run(n, blockMs, i -> {
            String current = MDC.get("requestId");
            if (current == null) {
                empty.incrementAndGet();
            } else if (current.equals(requestId)) {
                ok.incrementAndGet();
            } else {
                mismatch.incrementAndGet();
            }
        });

        String afterJoin = MDC.get("requestId");
        long durationMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("HARNESS_MDC requestId=%s kind=jenkins n=%d blockMs=%d ok=%d empty=%d mismatch=%d errors=0 afterJoin=%s durationMs=%d%n",
                requestId, n, blockMs, ok.get(), empty.get(), mismatch.get(), afterJoin, durationMs);
        System.out.flush();
        log.info("probe run done durationMs={}", durationMs);
        MDC.clear();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", requestId);
        m.put("kind", "jenkins");
        m.put("n", n);
        m.put("blockMs", blockMs);
        m.put("durationMs", durationMs);
        m.put("mdcOk", ok.get());
        m.put("mdcEmpty", empty.get());
        m.put("mdcMismatch", mismatch.get());
        m.put("errors", 0);
        m.put("afterJoin", afterJoin);
        return m;
    }

    private static void doBlocking(String kind, long blockMs) throws Exception {
        switch (kind) {
            case "sleep":
                try {
                    Thread.sleep(blockMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                break;
            case "ratelimit":
                // espelha o handler de rate-limit do caso Jenkins: sleep na thread worker
                RateLimitHandler.waitUntilReset(blockMs);
                break;
            case "http":
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + LocalBackends.HTTP_PORT + "/slow?ms=" + blockMs))
                        .timeout(Duration.ofSeconds(Math.max(10, blockMs / 1000 + 10)))
                        .GET().build();
                HTTP.send(req, HttpResponse.BodyHandlers.discarding());
                break;
            case "socket":
                try (Socket s = new Socket("127.0.0.1", LocalBackends.SOCKET_PORT)) {
                    PrintWriter w = new PrintWriter(s.getOutputStream(), true);
                    w.println(blockMs);
                    BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream()));
                    r.readLine();
                }
                break;
            case "lock":
                LockScenario.enter();
                break;
            case "cpu":
                long deadline = System.nanoTime() + blockMs * 1_000_000L;
                long acc = 0;
                while (System.nanoTime() < deadline) {
                    for (int k = 0; k < 1000; k++) {
                        acc += k * 31L;
                    }
                }
                if (acc == Long.MIN_VALUE) {
                    System.out.println(acc);
                }
                break;
            case "none":
                break;
            default:
                Thread.sleep(blockMs);
        }
    }
}

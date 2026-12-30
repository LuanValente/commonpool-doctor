package demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.commonpooldoctor.bootstrap.Bridge;
import dev.commonpooldoctor.bootstrap.TraceSnapshot;
import org.slf4j.MDC;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;

/**
 * Demo do M1 (WP3): dois modos.
 *
 * <p><b>run</b> (default, 1 comando): executa {@code GET /sleep} (8 itens x
 * 200 ms em parallelStream, MDC com endpoint {@code GET /sleep}) e
 * {@code GET /cpu} (10k itens CPU, endpoint {@code GET /cpu}), imprime o
 * resultado e encerra (o shutdown hook fecha o JFR).</p>
 *
 * <p><b>serve</b>: HttpServer do JDK com {@code /sleep} e {@code /cpu},
 * MDC por request. Flags legadas de attach ({@code --preload-forkjoin},
 * {@code --wait-ms}, {@code --allow-uninstrumented}) continuam aceitas.</p>
 */
public final class FixtureMain {
    private static final String REQUEST_ID = "req-m0-001";
    private static final String TRACE_ID = "trace-m0-abc";
    private static final String SPAN_ID = "span-m0-1";

    private FixtureMain() {
    }

    public static void main(String[] args) throws Exception {
        String mode = "run";
        boolean allowUninstrumented = false;
        boolean preload = false;
        long waitMs = 0L;
        int port = 8080;
        for (String arg : args) {
            if ("run".equals(arg) || "serve".equals(arg)) {
                mode = arg;
            } else if ("--allow-uninstrumented".equals(arg)) {
                allowUninstrumented = true;
            } else if ("--preload-forkjoin".equals(arg)) {
                preload = true;
            } else if (arg.startsWith("--wait-ms=")) {
                waitMs = Long.parseLong(arg.substring("--wait-ms=".length()));
            } else if (arg.startsWith("--port=")) {
                port = Integer.parseInt(arg.substring("--port=".length()));
            }
        }

        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.flush();

        if (preload) {
            int warm = IntStream.range(0, 16).parallel().sum();
            System.out.println("preload-forkjoin: sum=" + warm);
            System.out.flush();
        }
        if (waitMs > 0L) {
            Thread.sleep(waitMs);
        }

        System.out.println("bootstrap loaders: Bridge=" + Bridge.class.getClassLoader()
                + " TraceSnapshot=" + TraceSnapshot.class.getClassLoader());
        System.out.flush();

        if ("serve".equals(mode)) {
            serve(port);
        } else {
            run(allowUninstrumented);
        }
    }

    private static void run(boolean allowUninstrumented) {
        // GET /sleep
        putMdc(REQUEST_ID, TRACE_ID, SPAN_ID, SleepController.ENDPOINT);
        String before = mdcSnapshot();
        System.out.println("request thread: " + Thread.currentThread().getName()
                + " mdc antes=" + before);
        System.out.flush();

        List<String> lines = SleepController.work(0);
        int good = 0;
        for (String line : lines) {
            System.out.println(line);
            System.out.flush();
            if (line != null && line.contains(REQUEST_ID) && line.contains(TRACE_ID)
                    && line.contains(SPAN_ID) && line.contains(SleepController.ENDPOINT)) {
                good++;
            }
        }
        System.out.println("itens com snapshot valido: " + good + "/" + SleepController.ITEMS);

        String after = mdcSnapshot();
        System.out.println("MDC depois do join: " + after);
        boolean mdcIntact = before.equals(after);
        System.out.println("MDC intacto: " + mdcIntact);
        MDC.clear();

        // GET /cpu (sem bloqueio: nao deve aparecer no report)
        putMdc("req-m1-cpu-001", TRACE_ID, SPAN_ID, CpuController.ENDPOINT);
        long cpuSum = CpuController.work();
        System.out.println("GET /cpu sum=" + cpuSum + " itens=" + CpuController.ITEMS);
        System.out.flush();
        MDC.clear();

        if (!mdcIntact) {
            System.err.println("FALHA: MDC da thread do request mudou depois do join");
            System.exit(1);
        }
        if (!allowUninstrumented && good != SleepController.ITEMS) {
            System.err.println("FALHA: " + (SleepController.ITEMS - good) + " item(ns) sem snapshot esperado");
            System.exit(1);
        }
        if (allowUninstrumented && good == 0) {
            System.out.println("NOTA: nenhum snapshot visto (modo MAP stub/no-op ou instrumentacao inativa)");
        }
    }

    private static void serve(int port) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/sleep", new SleepHandler());
        server.createContext("/cpu", new CpuHandler());
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "demo-http");
            t.setDaemon(false);
            return t;
        }));
        server.start();
        System.out.println("SERVER READY port=" + server.getAddress().getPort()
                + " endpoints=/sleep,/cpu");
        System.out.flush();
        new CountDownLatch(1).await();
    }

    private static final class SleepHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws java.io.IOException {
            putMdc(REQUEST_ID, TRACE_ID, SPAN_ID, SleepController.ENDPOINT);
            try {
                List<String> lines = SleepController.work(0);
                respond(exchange, String.join("\n", lines) + "\n");
            } finally {
                MDC.clear();
            }
        }
    }

    private static final class CpuHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws java.io.IOException {
            putMdc("req-m1-cpu-001", TRACE_ID, SPAN_ID, CpuController.ENDPOINT);
            try {
                long sum = CpuController.work();
                respond(exchange, "GET /cpu sum=" + sum + " itens=" + CpuController.ITEMS + "\n");
            } finally {
                MDC.clear();
            }
        }
    }

    private static void respond(HttpExchange exchange, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void putMdc(String requestId, String traceId, String spanId, String endpoint) {
        MDC.put("requestId", requestId);
        MDC.put("traceId", traceId);
        MDC.put("spanId", spanId);
        MDC.put("endpoint", endpoint);
    }

    static String formatSnapshot(Object value) {
        if (value instanceof TraceSnapshot s) {
            StringBuilder sb = new StringBuilder("TraceSnapshot[requestId=");
            sb.append(s.requestId())
                    .append(", traceId=").append(s.traceId())
                    .append(", spanId=").append(s.spanId())
                    .append(", endpoint=").append(s.endpoint())
                    .append(", otelContext=").append(s.otelContext())
                    .append(']');
            return sb.toString();
        }
        return String.valueOf(value);
    }

    private static String mdcSnapshot() {
        return "{requestId=" + MDC.get("requestId")
                + ", traceId=" + MDC.get("traceId")
                + ", spanId=" + MDC.get("spanId")
                + ", endpoint=" + MDC.get("endpoint") + "}";
    }
}

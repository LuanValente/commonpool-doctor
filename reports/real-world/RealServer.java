import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.MDC;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

public final class RealServer {
    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 18080), 0);
        server.createContext("/work", new WorkHandler());
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "real-http");
            t.setDaemon(false);
            return t;
        }));
        server.start();
        System.out.println("READY18080");
        System.out.flush();
        new CountDownLatch(1).await();
    }

    static final class WorkHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws java.io.IOException {
            // requestId único por requisição, via query ?id=NN
            String q = ex.getRequestURI().getRawQuery();
            String id = "req-real-" + (q == null ? "x" : q.replace("id=", ""));
            MDC.put("requestId", id);
            MDC.put("endpoint", "GET /work");
            try {
                int sleepMs = 150;
                IntStream.range(0, 6).parallel().forEach(i -> {
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                byte[] b = ("ok " + id + "\n").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/plain");
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(b);
                }
            } finally {
                MDC.clear();
            }
        }
    }
}
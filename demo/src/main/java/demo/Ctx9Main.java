package demo;

import org.slf4j.MDC;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

/**
 * Fixture CTX-9: primeira stream com MDC; segunda (sequencial, mesma JVM)
 * sem MDC. Cada item registra o requestId visto dentro do stream.
 */
public final class Ctx9Main {
    public static void main(String[] args) throws Exception {
        MDC.put("requestId", "ctx9-first");
        List<String> first = run();
        MDC.remove("requestId");
        List<String> second = run();
        System.out.println("FIRST=" + first);
        System.out.println("SECOND=" + second);
        System.out.println("afterFirstMdc=" + MDC.get("requestId"));
    }

    private static List<String> run() {
        String[] seen = new String[8];
        IntStream.range(0, 8).parallel().forEach(i -> {
            seen[i] = MDC.get("requestId");
            try {
                Thread.sleep(30L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        List<String> out = new ArrayList<>();
        for (String s : seen) {
            out.add(String.valueOf(s));
        }
        return out;
    }
}
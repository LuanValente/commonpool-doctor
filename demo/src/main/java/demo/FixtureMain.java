package demo;

import dev.commonpooldoctor.bootstrap.Bridge;
import dev.commonpooldoctor.bootstrap.TraceSnapshot;
import org.slf4j.MDC;

import java.util.stream.IntStream;

/**
 * Demo do M0: endpoint /sleep com parallelStream de 8 itens, cada um com
 * Thread.sleep(200), MDC preenchido na thread do request. O buffer de eventos
 * do M0 (sem JFR) imprime "worker X tarefa Y viu snapshot Z" para todos os itens.
 */
public final class FixtureMain {
    private static final int ITEMS = 8;
    private static final long SLEEP_MS = 200L;
    private static final String REQUEST_ID = "req-m0-001";
    private static final String TRACE_ID = "trace-m0-abc";
    private static final String SPAN_ID = "span-m0-1";
    private static final String ENDPOINT = "/sleep";

    private FixtureMain() {
    }

    public static void main(String[] args) throws Exception {
        boolean allowUninstrumented = false;
        boolean preload = false;
        long waitMs = 0L;
        for (String arg : args) {
            if ("--allow-uninstrumented".equals(arg)) {
                allowUninstrumented = true;
            } else if ("--preload-forkjoin".equals(arg)) {
                preload = true;
            } else if (arg.startsWith("--wait-ms=")) {
                waitMs = Long.parseLong(arg.substring("--wait-ms=".length()));
            }
        }

        // PID para o teste de attach em runtime (agentmain).
        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.flush();

        if (preload) {
            // Força ForkJoinTask já carregada antes do attach -> agentmain cai em MAP.
            int warm = IntStream.range(0, 16).parallel().sum();
            System.out.println("preload-forkjoin: sum=" + warm);
            System.out.flush();
        }
        if (waitMs > 0L) {
            Thread.sleep(waitMs);
        }

        // Prova que o bridge veio do Bootstrap ClassLoader (loader == null).
        // Fica depois do wait para o alvo de attach (sem agente no boot) não tocar no Bridge antes do attach.
        System.out.println("bootstrap loaders: Bridge=" + Bridge.class.getClassLoader()
                + " TraceSnapshot=" + TraceSnapshot.class.getClassLoader());
        System.out.flush();

        // Thread do request (main) com MDC preenchido.
        MDC.put("requestId", REQUEST_ID);
        MDC.put("traceId", TRACE_ID);
        MDC.put("spanId", SPAN_ID);
        MDC.put("endpoint", ENDPOINT);
        String before = mdcSnapshot();
        System.out.println("request thread: " + Thread.currentThread().getName()
                + " mdc antes=" + before);
        System.out.flush();

        String[] lines = new String[ITEMS];
        boolean[] ok = new boolean[ITEMS];

        // GET /sleep: parallelStream de 8 itens com sleep(200).
        IntStream.range(0, ITEMS).parallel().mapToObj(i -> {
            Object current = Bridge.current();
            ok[i] = current instanceof TraceSnapshot snapshot
                    && REQUEST_ID.equals(snapshot.requestId())
                    && TRACE_ID.equals(snapshot.traceId())
                    && SPAN_ID.equals(snapshot.spanId())
                    && ENDPOINT.equals(snapshot.endpoint());
            lines[i] = "worker " + Thread.currentThread().getName()
                    + " tarefa " + i + " viu snapshot " + formatSnapshot(current);
            try {
                Thread.sleep(SLEEP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return i;
        }).toList();

        String after = mdcSnapshot();
        System.out.println("MDC depois do join: " + after);
        boolean mdcIntact = before.equals(after);
        System.out.println("MDC intacto: " + mdcIntact);

        int good = 0;
        for (int i = 0; i < ITEMS; i++) {
            System.out.println(lines[i] != null ? lines[i]
                    : "worker ? tarefa " + i + " viu snapshot null");
            if (ok[i]) {
                good++;
            }
        }
        System.out.println("itens com snapshot valido: " + good + "/" + ITEMS);
        System.out.flush();

        if (!mdcIntact) {
            System.err.println("FALHA: MDC da thread do request mudou depois do join");
            System.exit(1);
        }
        if (!allowUninstrumented && good != ITEMS) {
            System.err.println("FALHA: " + (ITEMS - good) + " item(ns) sem snapshot esperado");
            System.exit(1);
        }
        if (allowUninstrumented && good == 0) {
            System.out.println("NOTA: nenhum snapshot visto (modo MAP stub/no-op ou instrumentacao inativa)");
        }
    }

    /**
     * Formata o snapshot sem chamar TraceSnapshot.toString() gerado pelo record:
     * o ObjectMethods.toString() usa MethodHandles e gera ruido no
     * -Xlog:exceptions=info do JDK 21 em cada worker (nao e excecao do agente).
     */
    private static String formatSnapshot(Object value) {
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

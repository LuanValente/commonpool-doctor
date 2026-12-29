package demo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.IntStream;

/**
 * Controlador do endpoint /sleep do demo (WP3): 8 itens x 200 ms em
 * parallelStream. O Thread.sleep fica aqui, em metodo nomeado, para a
 * stack do evento de bloqueio mostrar exatamente onde o stream bloqueia.
 * Mesma interface de execucao paralela nos modos run e serve.
 */
public final class SleepController {
    static final int ITEMS = 8;
    static final long SLEEP_MS = 200L;
    static final String ENDPOINT = "GET /sleep";

    private SleepController() {
    }

    /** Executa os 8 itens em paralelo e devolve as linhas por tarefa. */
    static List<String> work(int ignored) {
        String[] lines = new String[ITEMS];
        IntStream.range(0, ITEMS).parallel().forEach(i -> {
            Object current = dev.commonpooldoctor.bootstrap.Bridge.current();
            lines[i] = "worker " + Thread.currentThread().getName()
                    + " tarefa " + i + " viu snapshot " + FixtureMain.formatSnapshot(current)
                    + " mdcRequestId=" + org.slf4j.MDC.get("requestId");
            block(i);
        });
        List<String> out = new ArrayList<>(ITEMS);
        for (String line : lines) {
            out.add(line == null ? "worker ? tarefa ? viu snapshot null" : line);
        }
        return out;
    }

    /** Ponto de bloqueio nomeado: a stack do jdk.ThreadSleep deve apontar aqui. */
    static void block(int i) {
        try {
            Thread.sleep(SLEEP_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String poolName() {
        return ForkJoinPool.commonPool().toString();
    }
}

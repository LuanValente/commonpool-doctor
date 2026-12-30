package demo;

import java.util.stream.LongStream;

/**
 * Controlador do endpoint /cpu do demo (WP3): 10k itens de trabalho CPU
 * em parallelStream, sem bloqueio. O report nao deve listar este endpoint
 * (nenhum evento de bloqueio acima do threshold).
 */
public final class CpuController {
    static final int ITEMS = 10_000;
    static final String ENDPOINT = "GET /cpu";

    private CpuController() {
    }

    static long work() {
        return LongStream.rangeClosed(1, ITEMS).parallel()
                .map(n -> {
                    long acc = 0L;
                    for (long k = 0; k < 1000L; k++) {
                        acc += (n * 31L + k) % 97L;
                    }
                    return acc;
                })
                .sum();
    }
}

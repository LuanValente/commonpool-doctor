package dev.commonpooldoctor.validation;

import java.util.function.IntConsumer;
import java.util.stream.IntStream;

/**
 * Replay falso de io.jenkins.pluginhealth.scoring.probes.ProbeEngine.run()
 * do caso jenkins-infra/plugin-health-scoring#939: submete o sweep de
 * plugins ao ForkJoinPool.commonPool via parallel() e cada tarefa bloqueia
 * em GitHubRateLimitHandler.WAIT (Thread.sleep).
 */
final class ProbeEngine {
    private ProbeEngine() {
    }

    static void run(int plugins, long waitMs, IntConsumer beforeBlocking) {
        IntStream.range(0, Math.max(0, plugins)).parallel().forEach(plugin -> {
            if (beforeBlocking != null) {
                beforeBlocking.accept(plugin);
            }
            runOn(plugin, waitMs);
        });
    }

    private static void runOn(int plugin, long waitMs) {
        // probe do plugin chama a API do GitHub e cai no handler WAIT
        GitHubRateLimitHandler.WAIT.onError(waitMs);
    }
}

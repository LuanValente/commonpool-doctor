package dev.commonpooldoctor.validation;

/**
 * Simula org.kohsuke.github.GitHubRateLimitHandler.WAIT do caso real
 * jenkins-infra/plugin-health-scoring#939: dorme ate o reset da quota
 * segurando o worker do commonPool.
 */
public final class RateLimitHandler {
    private RateLimitHandler() {
    }

    public static void waitUntilReset(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

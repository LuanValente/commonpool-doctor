package dev.commonpooldoctor.validation;

/**
 * Replay falso de org.kohsuke.github.GitHubRateLimitHandler$2.onError (WAIT):
 * dorme ate o reset da quota segurando a thread que o chamou.
 * Caso real: jenkins-infra/plugin-health-scoring#939.
 */
final class GitHubRateLimitHandler {
    private GitHubRateLimitHandler() {
    }

    static final Wait WAIT = new Wait();

    static final class Wait {
        void onError(long waitMs) {
            if (waitMs <= 0) {
                return;
            }
            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

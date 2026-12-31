package dev.commonpooldoctor.agent;

/**
 * Resolve classes da aplicacao (SLF4J/OTel) no classloader correto.
 *
 * <p>Em Spring Boot executavel (fat jar) as classes ficam em {@code BOOT-INF/lib}
 * e sao carregadas pelo LaunchedClassLoader, invisivel para o system
 * classloader. O premain roda antes da aplicacao, entao a resolucao e lazy:
 * acontece na primeira captura (thread de requisicao, TCCL = loader da app) e
 * o loader fica cacheado para o apply nas threads worker. Ordem: loader
 * cacheado -> system -> TCCL. Nunca lanca.</p>
 */
final class AppClassResolver {
    private static volatile ClassLoader cached;

    private AppClassResolver() {
    }

    static ClassLoader find(String resource) {
        try {
            ClassLoader c = cached;
            if (c != null && c.getResource(resource) != null) {
                return c;
            }
            ClassLoader sys = ClassLoader.getSystemClassLoader();
            if (sys != null && sys.getResource(resource) != null) {
                cached = sys;
                return sys;
            }
            ClassLoader tccl = null;
            try {
                tccl = Thread.currentThread().getContextClassLoader();
            } catch (Throwable ignored) {
                // TCCL indisponivel
            }
            if (tccl != null && tccl != sys && tccl.getResource(resource) != null) {
                cached = tccl;
                return tccl;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }
}

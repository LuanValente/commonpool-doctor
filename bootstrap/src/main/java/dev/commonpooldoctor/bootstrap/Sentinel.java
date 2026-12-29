package dev.commonpooldoctor.bootstrap;

/**
 * Objetos sentinela compartilhados pelo bootstrap.
 */
public final class Sentinel {
    private Sentinel() {
    }

    /**
     * Objeto único que significa "capturado, mas sem request".
     * É diferente de null ("não capturado").
     */
    public static final Object EMPTY = new Object();
}

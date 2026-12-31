package dev.commonpooldoctor.testapp;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/** Codigo de "aplicacao" para os testes do agente (fora do pacote dev.commonpooldoctor.agent). */
public final class Blocker {
    private Blocker() {
    }

    /** Dorme em loop ate stop; conta a conclusao em done. */
    public static void sleepLoop(AtomicBoolean stop, CountDownLatch done) {
        try {
            while (!stop.get()) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            done.countDown();
        }
    }
}

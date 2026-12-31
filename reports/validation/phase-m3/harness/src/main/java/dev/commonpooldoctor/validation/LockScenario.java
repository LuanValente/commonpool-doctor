package dev.commonpooldoctor.validation;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Scenario c: um holder segura o monitor por holdMs; workers esperam para entrar. */
public final class LockScenario {
    private static final Object LOCK = new Object();
    private static volatile CountDownLatch running;

    private LockScenario() {
    }

    public static void startHolder(long holdMs) throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (LOCK) {
                started.countDown();
                try {
                    Thread.sleep(holdMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            done.countDown();
        }, "harness-lock-holder");
        holder.setDaemon(true);
        holder.start();
        started.await(5, TimeUnit.SECONDS);
        running = done;
    }

    public static void enter() {
        synchronized (LOCK) {
            // adquiriu: sai imediatamente; o bloqueio foi a espera pelo holder
        }
    }

    public static void awaitDone() {
        CountDownLatch d = running;
        if (d != null) {
            try {
                d.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

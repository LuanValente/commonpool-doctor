package dev.commonpooldoctor.agent;

/** Só para testes do CLI: simula espera de monitor no emit do agente e sleep periodico do sampler. */
public final class TaskListenerImpl {
    private TaskListenerImpl() {
    }

    public static void emit() {
        try {
            Thread.sleep(80L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void sleepQuietly() {
        try {
            Thread.sleep(80L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

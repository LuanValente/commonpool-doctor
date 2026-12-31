package dev.commonpooldoctor.agent;

/** Só para testes do CLI: simula a espera de monitor dentro do emit do agente. */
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
}

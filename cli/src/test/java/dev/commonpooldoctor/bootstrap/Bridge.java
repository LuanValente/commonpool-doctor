package dev.commonpooldoctor.bootstrap;

import dev.commonpooldoctor.CpDTaskExecEvent;
import dev.commonpooldoctor.agent.TaskListenerImpl;

/** Só para testes do CLI: pilha de emissão do agente (bootstrap -> agent), sem frames de aplicação. */
public final class Bridge {
    private Bridge() {
    }

    /** Cria e inicia a thread worker dentro do proprio pacote do agente (sem frame de aplicacao). */
    public static Thread startWorkerWithEmit() {
        Thread t = new Thread(Bridge::runWorkerWithEmit, "ForkJoinPool.commonPool-worker-1");
        t.start();
        return t;
    }

    public static void runWorkerWithEmit() {
        long startMs = System.currentTimeMillis();
        long startNs = System.nanoTime();
        exit();
        long durationNanos = System.nanoTime() - startNs;
        CpDTaskExecEvent ev = new CpDTaskExecEvent();
        ev.taskClass = "demo.CpuOnly$$Lambda";
        ev.poolKind = 0;
        ev.startEpochMillis = startMs;
        ev.durationNanos = durationNanos;
        ev.sample = false;
        ev.commit();
    }

    public static void exit() {
        TaskListenerImpl.emit();
    }

    /** Thread worker com sleep periodico do agente (sleepQuietly), sem contencao real. */
    public static Thread startWorkerWithIdle() {
        Thread t = new Thread(Bridge::runWorkerWithIdle, "ForkJoinPool.commonPool-worker-1");
        t.start();
        return t;
    }

    public static void runWorkerWithIdle() {
        long startMs = System.currentTimeMillis();
        long startNs = System.nanoTime();
        TaskListenerImpl.sleepQuietly();
        long durationNanos = System.nanoTime() - startNs;
        CpDTaskExecEvent ev = new CpDTaskExecEvent();
        ev.taskClass = "demo.Idle$$Lambda";
        ev.poolKind = 0;
        ev.startEpochMillis = startMs;
        ev.durationNanos = durationNanos;
        ev.sample = false;
        ev.commit();
    }
}

package dev.commonpooldoctor.agent;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Episódio de starvation do commonPool (schema v1 — doc 07 §1.2).
 * Emitido pelo sampler no fim do episódio (e {@code partial=true} a cada
 * {@code starvation.maxEventInterval}); o CLI mescla parciais do mesmo início e
 * confirma ou mantém como candidato a partir dos eventos de bloqueio JFR (D-22).
 */
@Name("dev.commonpooldoctor.CpDStarvation")
@Category("commonpooldoctor")
@Description("Episódio de starvation do commonPool")
@StackTrace(false)
final class CpDStarvation extends Event {
    @Description("Início do episódio (epoch ms)")
    long startEpochMillis;

    @Description("Duração do episódio (ms)")
    long durationMillis;

    @Description("0 = BLOCKED_ALL, 1 = SATURATED")
    int kind;

    @Description("Pico de queuedTask + queuedSubmission")
    int peakQueued;

    @Description("parallelism do commonPool")
    int parallelism;

    @Description("poolSize no pico")
    int poolSize;

    @Description("activeThreadCount no pico")
    int activeAtPeak;

    @Description("runningThreadCount no pico (informativo; no JDK 25+ retorna 0 mesmo em CPU)")
    int runningAtPeak;

    @Description("Delta de stealCount no episódio")
    long stealDelta;

    @Description("true = emitido no meio do episódio (maxEventInterval)")
    boolean partial;

    @Description("Total de amostras do episódio")
    int samples;

    @Description("Amostras em que >= required workers distintos do commonPool estavam bloqueados (não ociosos): WAITING/TIMED_WAITING/BLOCKED ou RUNNABLE com topo nativo de E/S")
    int blockedSamples;

    @Description("Pico de workers distintos do commonPool bloqueados (não ociosos) numa amostra: WAITING/TIMED_WAITING/BLOCKED ou RUNNABLE com topo nativo de E/S")
    int blockedThreadCount;

    @Description("Mínimo de workers bloqueados exigido para confirmar o episódio")
    int requiredBlockedWorkers;

    @Description("Assinaturas distintas de pilha de workers bloqueados, uma por linha no formato worker|frames (máx 5, 320 chars)")
    String blockedStacks;
}
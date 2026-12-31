package dev.commonpooldoctor;

import jdk.jfr.Event;
import jdk.jfr.Name;

/** Evento JFR de teste com o mesmo nome/fields de dev.commonpooldoctor.agent.CpDStarvation. */
@Name("dev.commonpooldoctor.CpDStarvation")
public final class CpDStarvationEvent extends Event {
    public long startEpochMillis;
    public long durationMillis;
    public int kind;
    public int peakQueued;
    public int parallelism;
    public int poolSize;
    public int activeAtPeak;
    public int runningAtPeak;
    public long stealDelta;
    public boolean partial;
    public int samples;
    public int blockedSamples;
    public int blockedThreadCount;
    public int requiredBlockedWorkers;
    public String blockedStacks;
}

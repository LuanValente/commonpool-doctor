package dev.commonpooldoctor;

import jdk.jfr.Event;
import jdk.jfr.Name;

/** Evento JFR de teste com o mesmo nome/fields de dev.commonpooldoctor.agent.CpDTaskExec (doc 07 §1.1). */
@Name("dev.commonpooldoctor.CpDTaskExec")
public final class CpDTaskExecEvent extends Event {
    public String taskClass;
    public int poolKind;
    public long startEpochMillis;
    public long durationNanos;
    public String requestId;
    public String traceId;
    public String spanId;
    public String endpoint;
    public boolean sample;
}

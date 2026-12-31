package dev.commonpooldoctor;

import jdk.jfr.Event;
import jdk.jfr.Name;

/** Evento JFR de teste com o mesmo nome/fields de dev.commonpooldoctor.agent.CpDTaskStart. */
@Name("dev.commonpooldoctor.CpDTaskStart")
public final class CpDTaskStartEvent extends Event {
    public String taskClass;
    public int poolKind;
    public long startEpochMillis;
    public String requestId;
    public String traceId;
    public String spanId;
    public String endpoint;
}

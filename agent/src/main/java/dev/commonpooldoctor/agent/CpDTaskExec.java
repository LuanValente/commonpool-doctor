package dev.commonpooldoctor.agent;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Intervalo de execução de uma tarefa em worker (schema v1 — doc 07 §1.1).
 *
 * <p>Emitido pelo {@link TaskListenerImpl} no exit do {@code doExec}. O CLI usa
 * {@code startEpochMillis} + {@code durationNanos} deste evento — nunca o
 * timestamp do JFR — para o join temporal (doc 06 §3).</p>
 */
@Name("dev.commonpooldoctor.CpDTaskExec")
@Category("commonpooldoctor")
@Description("Intervalo de execução de uma tarefa ForkJoinTask em worker")
@StackTrace(false)
final class CpDTaskExec extends Event {
    @Description("Nome da classe da tarefa")
    String taskClass;

    @Description("0=commonPool, 1=outro ForkJoinPool, 2=thread chamadora")
    int poolKind;

    @Description("Início do doExec (epoch ms)")
    long startEpochMillis;

    @Description("Duração do doExec (ns)")
    long durationNanos;

    @Description("requestId do snapshot")
    String requestId;

    @Description("traceId do snapshot")
    String traceId;

    @Description("spanId do snapshot")
    String spanId;

    @Description("endpoint do snapshot")
    String endpoint;

    @Description("true quando emitido em mode=sample")
    boolean sample;
}

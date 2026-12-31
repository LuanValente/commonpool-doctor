package dev.commonpooldoctor.agent;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Inicio de execucao de uma tarefa em worker (schema v1 — doc 07 §1.1).
 *
 * <p>Emitido pelo {@link TaskListenerImpl} no {@code enter} do {@code doExec}.
 * O CLI pareia com {@code CpDTaskExec} pelo inicio da tarefa; um start sem exec
 * correspondente e uma tarefa ainda em andamento (parcial) na morte/parada da
 * gravacao. Para garantir o pareamento exato, quando este evento esta habilitado
 * o {@code CpDTaskExec} tambem e emitido para toda tarefa (inclusive curtas).</p>
 */
@Name("dev.commonpooldoctor.CpDTaskStart")
@Category("commonpooldoctor")
@Description("Inicio de execucao de uma tarefa ForkJoinTask em worker")
@StackTrace(false)
final class CpDTaskStart extends Event {
    @Description("Nome da classe da tarefa")
    String taskClass;

    @Description("0=commonPool, 1=outro ForkJoinPool, 2=thread chamadora")
    int poolKind;

    @Description("Inicio do doExec (epoch ms)")
    long startEpochMillis;

    @Description("requestId do snapshot")
    String requestId;

    @Description("traceId do snapshot")
    String traceId;

    @Description("spanId do snapshot")
    String spanId;

    @Description("endpoint do snapshot")
    String endpoint;
}

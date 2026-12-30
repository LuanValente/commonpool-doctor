package dev.commonpooldoctor.bootstrap;

/**
 * Gancho de execução de tarefa, chamado pelo {@link Bridge} dentro de
 * {@code enter}/{@code exit} do {@code doExec}.
 *
 * <p>Contrato (doc 06 §2): o listener só é chamado quando o {@code enter}
 * correspondente não foi {@code SKIP} (guarda de reentrância inativa); logo
 * {@code enter} e {@code exit} sempre vêm em pares empilha/desempilha para a
 * mesma tarefa, na ordem LIFO da thread. Nenhuma implementação pode lançar —
 * o Bridge também protege as chamadas com catch (Throwable).</p>
 */
public interface TaskListener {
    /** Chamado no enter do doExec, já com o contexto efetivo instalado. */
    void enter(Object task, Object ctx);

    /** Chamado no exit do doExec (inclusive em exceção), antes da restauração. */
    void exit(Object task);
}

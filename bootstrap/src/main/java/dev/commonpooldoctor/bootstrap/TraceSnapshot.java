package dev.commonpooldoctor.bootstrap;

/**
 * Snapshot imutável da identidade de um request.
 *
 * <p>Não referencia Thread, ForkJoinTask, Class nem ClassLoader. O contexto OTel
 * é opaco para o bootstrap e só é preenchido quando a propagação OTel está ligada.</p>
 */
public record TraceSnapshot(String requestId, String traceId, String spanId,
                            String endpoint, Object otelContext) {
    // record final: campos finais, equals/hashCode/toString gerados pelo compilador.
}

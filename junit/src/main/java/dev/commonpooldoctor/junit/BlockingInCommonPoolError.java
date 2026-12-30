package dev.commonpooldoctor.junit;

/**
 * Erro lançado pela extensão quando o teste bloqueia o commonPool.
 * Mensagem no formato do US-4 (doc 01):
 * {@code GET /x bloqueou 214 ms em ForkJoinPool.commonPool-worker-2 [requestId=... spanId=...]}
 * seguida da stack enxuta do bloqueio.
 */
public class BlockingInCommonPoolError extends AssertionError {
    private final long durationMs;
    private final String threadName;
    private final String eventType;
    private final String requestId;
    private final String endpoint;
    private final String stackSummary;

    public BlockingInCommonPoolError(long durationMs, String threadName, String eventType,
                                     String requestId, String endpoint, String stackSummary) {
        super(buildMessage(durationMs, threadName, eventType, requestId, endpoint, stackSummary));
        this.durationMs = durationMs;
        this.threadName = threadName;
        this.eventType = eventType;
        this.requestId = requestId;
        this.endpoint = endpoint;
        this.stackSummary = stackSummary;
    }

    private static String buildMessage(long durationMs, String threadName, String eventType,
                                       String requestId, String endpoint, String stackSummary) {
        String where = endpoint != null ? endpoint : "commonPool";
        StringBuilder sb = new StringBuilder();
        sb.append(where).append(" bloqueou ").append(durationMs).append(" ms em ").append(threadName);
        if (eventType != null) {
            sb.append(" [").append(eventType).append("]");
        }
        if (requestId != null) {
            sb.append(" [requestId=").append(requestId).append("]");
        }
        if (stackSummary != null && !stackSummary.isEmpty()) {
            sb.append("\nstack:\n").append(stackSummary);
        }
        return sb.toString();
    }

    public long durationMs() { return durationMs; }
    public String threadName() { return threadName; }
    public String eventType() { return eventType; }
    public String requestId() { return requestId; }
    public String endpoint() { return endpoint; }
    public String stackSummary() { return stackSummary; }
}
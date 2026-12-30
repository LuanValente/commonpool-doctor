package dev.commonpooldoctor.junit;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.Optional;

/**
 * Extensão JUnit 5 do modo teste (doc 10 M2). Uso:
 * {@code @ExtendWith(CommonPoolDoctorExtension.class)} na classe e
 * {@link FailOnCommonPoolBlocking} no método/classe.
 *
 * <p>Abre um {@link BlockingListener} (RecordingStream em memória) no início
 * do teste; no fim, faz o join síncrono e, se houver bloqueio em worker do
 * commonPool >= {@code minBlockedMs}, lança {@link BlockingInCommonPoolError}
 * com duração, thread, request/endpoint (se o agente estiver ativo) e stack.
 * Sem anotação, a extensão é inerte. Se o teste já falhou, a falha original
 * é preservada (a extensão não lança por cima).</p>
 */
public final class CommonPoolDoctorExtension implements BeforeEachCallback, AfterEachCallback {
    private static final ExtensionContext.Namespace NS =
            ExtensionContext.Namespace.create("commonpool-doctor");
    private static final String KEY = "listener";

    @Override
    public void beforeEach(ExtensionContext context) {
        if (findAnnotation(context).isEmpty()) {
            return;
        }
        long minMs = findAnnotation(context).map(FailOnCommonPoolBlocking::minBlockedMs).orElse(10L);
        try {
            BlockingListener listener = new BlockingListener(Math.max(1L, minMs));
            context.getStore(NS).put(KEY, listener);
        } catch (Throwable ignored) {
            // sem stream (JDK sem JFR): extensão inerte, teste segue normal
        }
    }

    @Override
    public void afterEach(ExtensionContext context) {
        Object stored = context.getStore(NS).remove(KEY, Object.class);
        if (!(stored instanceof BlockingListener listener)) {
            return;
        }
        Throwable testError = context.getExecutionException().orElse(null);
        try {
            if (testError == null) {
                long minMs = findAnnotation(context).map(FailOnCommonPoolBlocking::minBlockedMs).orElse(10L);
                // o RecordingStream entrega em lotes: espera curta até o pior bloqueio aparecer
                BlockingListener.Block worst = listener.worst(Math.max(1L, minMs));
                long deadline = System.nanoTime() + 1_000_000_000L;
                while (worst == null && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    worst = listener.worst(Math.max(1L, minMs));
                }
                if (worst != null) {
                    throw new BlockingInCommonPoolError(worst.durationMs, worst.threadName,
                            worst.eventType, worst.requestId, worst.endpoint, worst.stack);
                }
            }
        } finally {
            listener.close();
        }
    }

    private static Optional<FailOnCommonPoolBlocking> findAnnotation(ExtensionContext context) {
        try {
            Optional<Method> testMethod = context.getTestMethod();
            if (testMethod.isPresent()) {
                FailOnCommonPoolBlocking onMethod = testMethod.get().getAnnotation(FailOnCommonPoolBlocking.class);
                if (onMethod != null) {
                    return Optional.of(onMethod);
                }
            }
            return context.getTestClass()
                    .map(c -> c.getAnnotation(FailOnCommonPoolBlocking.class))
                    .filter(Objects::nonNull);
        } catch (Throwable ignored) {
            return Optional.empty();
        }
    }
}
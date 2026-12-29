package dev.commonpooldoctor.junit;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Falha o teste se algum worker do {@code ForkJoinPool.commonPool} bloquear
 * por pelo menos {@link #minBlockedMs()} durante o teste (doc 10, M2).
 *
 * <p>Use junto com {@link CommonPoolDoctorExtension}:
 * {@code @ExtendWith(CommonPoolDoctorExtension.class)} na classe e esta
 * anotação no método ou na classe. Sem o agente em execução, o casamento é
 * por nome da thread worker ({@code ForkJoinPool.commonPool-worker-N}).</p>
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface FailOnCommonPoolBlocking {
    /** Duração mínima (ms) do bloqueio para falhar o teste. Default 10 ms (doc 07 §2.1). */
    long minBlockedMs() default 10L;
}
package dev.commonpooldoctor.agent;

import dev.commonpooldoctor.bootstrap.Bridge;
import net.bytebuddy.asm.Advice;

/**
 * Advice inline do modo FIELD. É copiado para dentro de ForkJoinTask; a classe
 * FieldAdvice nunca é carregada em runtime pelo bytecode transformado. Só
 * referencia o Bridge (bootstrap) e tipos JDK.
 */
public final class FieldAdvice {
    private FieldAdvice() {
    }

    /** Advice de OnMethodEnter de fork(): captura/herda uma única vez. */
    public static final class Fork {
        private Fork() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.FieldValue(value = "$cpd$ctx", readOnly = false) Object ctx) {
            if (ctx == null) {
                Object captured = Bridge.currentForFork();
                if (captured != null) {
                    ctx = captured; // write-back do FieldValue(readOnly = false)
                }
            }
        }
    }

    /** Advice de OnMethodEnter/OnMethodExit de doExec(): salva prev e restaura no exit. */
    public static final class Exec {
        private Exec() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.This Object task,
                                 @Advice.FieldValue("$cpd$ctx") Object ctx,
                                 @Advice.Local("cpdPrev") Object prev,
                                 @Advice.Local("cpdScope") AutoCloseable scope) {
            prev = Bridge.enter(task, ctx);
            scope = Bridge.applyAppContext(ctx);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.This Object task,
                                @Advice.Local("cpdPrev") Object prev,
                                @Advice.Local("cpdScope") AutoCloseable scope) {
            Bridge.exit(task, prev, scope);
        }
    }

    /** Advice de OnMethodExit de reinitialize(): zera o campo (doc 08 H). */
    public static final class Reinit {
        private Reinit() {
        }

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void exit(@Advice.FieldValue(value = "$cpd$ctx", readOnly = false) Object ctx) {
            ctx = null;
        }
    }
}

package dev.commonpooldoctor.agent;

import dev.commonpooldoctor.bootstrap.Bridge;
import net.bytebuddy.asm.Advice;

/**
 * Advice inline do modo MAP (sem campo; doc 04 §6 / doc 08 A). É copiado para
 * dentro de ForkJoinTask; nunca é carregado em runtime pelo bytecode
 * transformado. Só referencia o Bridge (bootstrap) e tipos JDK.
 *
 * <p>Um único lookup de mapa por {@code doExec}, via {@code @Advice.Local("cpdCtx")}.</p>
 */
public final class MapAdvice {
    private MapAdvice() {
    }

    /** OnMethodEnter de fork(): publica o contexto atual se ausente. */
    public static final class Fork {
        private Fork() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.This Object task) {
            Bridge.mapOnFork(task);
        }
    }

    /** OnMethodEnter/OnMethodExit de doExec(): 1 lookup, enter/exit pareados. */
    public static final class Exec {
        private Exec() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.This Object task,
                                 @Advice.Local("cpdCtx") Object ctx,
                                 @Advice.Local("cpdPrev") Object prev,
                                 @Advice.Local("cpdScope") AutoCloseable scope) {
            ctx = Bridge.mapGet(task);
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

    /** OnMethodExit de reinitialize(): remove do mapa (doc 08 H). */
    public static final class Reinit {
        private Reinit() {
        }

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void exit(@Advice.This Object task) {
            Bridge.mapRemove(task);
        }
    }
}

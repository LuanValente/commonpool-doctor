package dev.commonpooldoctor.agent;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.modifier.SyntheticState;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.pool.TypePool;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.Collections;

/**
 * Transformer do M0: só atua em java/util/concurrent/ForkJoinTask.
 *
 * FIELD vs MAP é decidido por classBeingRedefined == null (sem corrida):
 * - load-time + !forceMap -> campo $cpd$ctx + advice inline em fork()/doExec();
 * - retransformação/attach ou mode=map -> stub MAP sem quebra (no-op no M0).
 */
final class CpdTransformer implements ClassFileTransformer {
    private static final String FORK_JOIN_TASK_INTERNAL = "java/util/concurrent/ForkJoinTask";
    private static final String FORK_JOIN_TASK_NAME = "java.util.concurrent.ForkJoinTask";
    private static final String FIELD_NAME = "$cpd$ctx";

    private final Config cfg;
    private volatile String lastMode = "NONE";
    private volatile String lastError;

    CpdTransformer(Config cfg) {
        this.cfg = cfg;
    }

    String lastMode() {
        return lastMode;
    }

    String lastError() {
        return lastError;
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className,
                            Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                            byte[] classfileBuffer) throws IllegalClassFormatException {
        if (className == null || !FORK_JOIN_TASK_INTERNAL.equals(className)) {
            return null;
        }
        try {
            boolean fieldAllowed = (classBeingRedefined == null) && !cfg.isForceMap();
            if (fieldAllowed) {
                try {
                    byte[] transformed = fieldMode(classfileBuffer);
                    lastMode = "FIELD";
                    dump(transformed);
                    return transformed;
                } catch (Throwable t) {
                    // Nunca deixa uma classe com advice FIELD sem o campo.
                    lastMode = "MAP";
                    lastError = String.valueOf(t);
                }
            } else {
                lastMode = "MAP";
            }
            return mapMode(classfileBuffer);
        } catch (Throwable t) {
            lastMode = "NONE";
            lastError = String.valueOf(t);
            return null;
        }
    }

    /**
     * Modo FIELD: injeta $cpd$ctx (private transient synthetic) e inlined advice em
     * fork() e doExec(). Não adiciona métodos. Não instrumenta invoke(),
     * exec(), reinitialize(), ForkJoinPool nem Stream no M0.
     */
    private byte[] fieldMode(byte[] original) throws Exception {
        ClassFileLocator locator = new ClassFileLocator.Compound(
                new ClassFileLocator.Simple(Collections.singletonMap(FORK_JOIN_TASK_NAME, original)),
                ClassFileLocator.ForClassLoader.ofBootLoader());
        TypePool typePool = new TypePool.Default.WithLazyResolution(
                new TypePool.CacheProvider.Simple(), locator, TypePool.Default.ReaderMode.FAST);
        TypeDescription typeDescription = typePool.describe(FORK_JOIN_TASK_NAME).resolve();

        boolean hasField = false;
        for (FieldDescription.InDefinedShape field : typeDescription.getDeclaredFields()) {
            if (FIELD_NAME.equals(field.getName())) {
                hasField = true;
                break;
            }
        }

        DynamicType.Builder<?> builder = new ByteBuddy().redefine(typeDescription, locator);
        if (!hasField) {
            // Byte Buddy nao tem FieldManifestation.TRANSIENT: usa os flags JVM crus.
            int flags = Visibility.PRIVATE.getMask()
                    | java.lang.reflect.Modifier.TRANSIENT
                    | SyntheticState.SYNTHETIC.getMask();
            builder = builder.defineField(FIELD_NAME, Object.class, flags);
        }
        builder = builder
                .visit(Advice.to(FieldAdvice.Fork.class).on(
                        ElementMatchers.named("fork").and(ElementMatchers.takesArguments(0))))
                .visit(Advice.to(FieldAdvice.Exec.class).on(
                        ElementMatchers.named("doExec").and(ElementMatchers.takesArguments(0))));
        return builder.make().getBytes();
    }

    /** Modo MAP do M0: stub que não quebra (schema idêntico ao original). */
    private byte[] mapMode(byte[] original) {
        if (cfg.dumpDir() != null) {
            dump(original);
        }
        return null;
    }

    private void dump(byte[] bytes) {
        String dir = cfg.dumpDir();
        if (dir == null || bytes == null) {
            return;
        }
        try {
            Path out = Paths.get(dir).resolve("java").resolve("util")
                    .resolve("concurrent").resolve("ForkJoinTask.class");
            Path parent = out.getParent();
            if (parent != null && !Files.isDirectory(parent)) {
                Files.createDirectories(parent);
            }
            Files.write(out, bytes);
        } catch (Throwable ignored) {
            // dump é apenas artefato de teste do M0
        }
    }
}

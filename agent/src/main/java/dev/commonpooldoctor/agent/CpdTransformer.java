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
 * Transformer: só atua em java/util/concurrent/ForkJoinTask.
 *
 * <p>FIELD vs MAP é decidido por {@code classBeingRedefined == null} (sem corrida):
 * load-time + !forceMap -> campo {@code $cpd$ctx} + advice inline em
 * {@code fork()}/{@code doExec()}/{@code reinitialize()}; retransformação/attach
 * ou {@code mode=map} -> advice MAP (sem campo), contexto no mapa do bootstrap.</p>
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
     * fork(), doExec() e reinitialize(). Não adiciona métodos.
     */
    private byte[] fieldMode(byte[] original) throws Exception {
        ClassFileLocator locator = locatorFor(original);
        TypeDescription typeDescription = describe(locator);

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
                        ElementMatchers.named("doExec").and(ElementMatchers.takesArguments(0))))
                .visit(Advice.to(FieldAdvice.Reinit.class).on(
                        ElementMatchers.named("reinitialize").and(ElementMatchers.takesArguments(0))));
        return builder.make().getBytes();
    }

    /**
     * Modo MAP: advice inline em fork()/doExec()/reinitialize() sem campo nem método
     * novo; o contexto vive no TaskContextMap do bootstrap (schema idêntico).
     */
    private byte[] mapMode(byte[] original) throws Exception {
        ClassFileLocator locator = locatorFor(original);
        TypeDescription typeDescription = describe(locator);
        byte[] transformed = new ByteBuddy().redefine(typeDescription, locator)
                .visit(Advice.to(MapAdvice.Fork.class).on(
                        ElementMatchers.named("fork").and(ElementMatchers.takesArguments(0))))
                .visit(Advice.to(MapAdvice.Exec.class).on(
                        ElementMatchers.named("doExec").and(ElementMatchers.takesArguments(0))))
                .visit(Advice.to(MapAdvice.Reinit.class).on(
                        ElementMatchers.named("reinitialize").and(ElementMatchers.takesArguments(0))))
                .make().getBytes();
        dump(transformed);
        return transformed;
    }

    private ClassFileLocator locatorFor(byte[] original) {
        return new ClassFileLocator.Compound(
                new ClassFileLocator.Simple(Collections.singletonMap(FORK_JOIN_TASK_NAME, original)),
                ClassFileLocator.ForClassLoader.ofBootLoader());
    }

    private TypeDescription describe(ClassFileLocator locator) {
        TypePool typePool = new TypePool.Default.WithLazyResolution(
                new TypePool.CacheProvider.Simple(), locator, TypePool.Default.ReaderMode.FAST);
        return typePool.describe(FORK_JOIN_TASK_NAME).resolve();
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
            // dump é apenas artefato de teste
        }
    }
}

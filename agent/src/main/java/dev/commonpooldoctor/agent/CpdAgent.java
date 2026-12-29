package dev.commonpooldoctor.agent;

import java.io.File;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.jar.JarFile;

/**
 * Agente commonpool-doctor (M0).
 *
 * O premain segue a ordem do doc 04 §3. Qualquer falha é capturada em
 * catch (Throwable) e a aplicação continua rodando sem instrumentação.
 */
public final class CpdAgent {
    private static final String FORK_JOIN_TASK = "java.util.concurrent.ForkJoinTask";
    private static final String BRIDGE = "dev.commonpooldoctor.bootstrap.Bridge";
    private static final String BOOTSTRAP_RESOURCE = "/META-INF/cpd/bootstrap.jar";
    private static final String FALLBACK_VERSION = "dev";
    private static final List<JarFile> KEEP_OPEN = new ArrayList<>();

    private CpdAgent() {
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        try {
            install(agentArgs, inst, "premain");
        } catch (Throwable t) {
            failure("premain", t);
        }
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        try {
            install(agentArgs, inst, "agentmain");
        } catch (Throwable t) {
            failure("agentmain", t);
        }
    }

    private static void install(String agentArgs, Instrumentation inst, String source) throws Throwable {
        // 1-2. Config a partir de agentArgs + system properties.
        Config cfg = Config.load(agentArgs, System.getProperties());
        if (!cfg.enabled()) {
            banner("DISABLED", source);
            return;
        }

        // 3. Extrai o bootstrap jar e anexa ao bootstrap ANTES de tocar em ForkJoinTask.
        appendBootstrap(inst, cfg);

        // 4. Checagem de capacidade sem inicializar nem carregar ForkJoinTask.
        boolean loadedBefore = false;
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            if (FORK_JOIN_TASK.equals(loaded.getName())) {
                loadedBefore = true;
                break;
            }
        }

        // 5. Registra o transformer antes de carregar/retransformar ForkJoinTask.
        CpdTransformer transformer = new CpdTransformer(cfg);
        inst.addTransformer(transformer, true);

        // 6. Load-time -> FIELD; já carregada -> retransform -> MAP.
        String mode;
        if (loadedBefore) {
            Class<?> fjt = Class.forName(FORK_JOIN_TASK, false, null);
            if (!inst.isModifiableClass(fjt)) {
                mode = "NONE";
            } else {
                inst.retransformClasses(fjt);
                mode = transformer.lastMode();
                if ("NONE".equals(mode)) {
                    mode = "MAP";
                }
            }
        } else {
            Class<?> fjt = Class.forName(FORK_JOIN_TASK, false, null);
            mode = transformer.lastMode();
            if ("NONE".equals(mode)) {
                // Classe carregada entre a checagem e o Class.forName: cai para MAP.
                if (inst.isModifiableClass(fjt)) {
                    inst.retransformClasses(fjt);
                    mode = transformer.lastMode();
                    if ("NONE".equals(mode)) {
                        mode = "MAP";
                    }
                } else {
                    mode = "NONE";
                }
            }
        }

        // 7. Bridge.init(...) via MethodHandles (provedores resolvidos fora do hook).
        //    O mapa MAP e criado aqui (bootstrap, via handles) para o modo degradado.
        Supplier<Object> capture = BoundaryCapture.create(cfg);
        initBridge(capture, null);
        initTaskMap(cfg);

        // 8. Banner: uma linha com modo, versão e JDK.
        banner(mode, source);

        String fieldError = transformer.lastError();
        if (fieldError != null) {
            System.err.println("[commonpool-doctor] FIELD fallback: " + fieldError);
            System.err.flush();
        }
        if (cfg.verbose()) {
            System.err.println("[commonpool-doctor] propagate=" + cfg.propagate()
                    + " mode.config=" + cfg.get("mode", "auto"));
            System.err.flush();
        }
    }

    private static void appendBootstrap(Instrumentation inst, Config cfg) throws Exception {
        File jarFile;
        String configured = cfg.bootstrapJar();
        if (configured != null) {
            jarFile = new File(configured);
        } else {
            try (InputStream in = CpdAgent.class.getResourceAsStream(BOOTSTRAP_RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException("resource not found: " + BOOTSTRAP_RESOURCE);
                }
                File tmp = File.createTempFile("commonpool-doctor-bootstrap-", ".jar");
                tmp.deleteOnExit();
                Files.copy(in, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                jarFile = tmp;
            }
        }
        JarFile jar = new JarFile(jarFile);
        KEEP_OPEN.add(jar);
        inst.appendToBootstrapClassLoaderSearch(jar);
    }

    private static void initBridge(Supplier<Object> capture,
                                   Function<Object, AutoCloseable> attacher) throws Throwable {
        Class<?> bridge = Class.forName(BRIDGE, false, null);
        MethodHandle init = MethodHandles.publicLookup().findStatic(
                bridge,
                "init",
                MethodType.methodType(void.class, Supplier.class, Function.class));
        init.invoke(capture, attacher);
    }

    /** Cria o TaskContextMap no bootstrap (modo MAP) e registra no Bridge. */
    private static void initTaskMap(Config cfg) {
        try {
            Class<?> bridge = Class.forName(BRIDGE, false, null);
            Class<?> mapClass = Class.forName(
                    "dev.commonpooldoctor.bootstrap.TaskContextMap", false, null);
            Class<?> listenerClass = Class.forName(
                    "dev.commonpooldoctor.bootstrap.TaskListener", false, null);
            Object map = MethodHandles.publicLookup()
                    .findConstructor(mapClass, MethodType.methodType(void.class, long.class))
                    .invoke(cfg.mapMaxEntries());
            MethodHandles.publicLookup()
                    .findStatic(bridge, "initTaskTracking",
                            MethodType.methodType(void.class, listenerClass, mapClass))
                    .invoke(null, map);
        } catch (Throwable t) {
            try {
                System.err.println("[commonpool-doctor] MAP context map unavailable; "
                        + "degraded attribution: " + t);
                System.err.flush();
            } catch (Throwable ignored) {
                // nada a fazer
            }
        }
    }

    private static void banner(String mode, String source) {
        String jdk = System.getProperty("java.version", "unknown");
        System.err.println("[commonpool-doctor] version=" + version()
                + " mode=" + mode + " jdk=" + jdk + " source=" + source);
        System.err.flush();
    }

    private static void failure(String source, Throwable t) {
        try {
            System.err.println("[commonpool-doctor] " + source
                    + " failed; app continues without instrumentation: " + t);
            System.err.flush();
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    private static String version() {
        try {
            String v = CpdAgent.class.getPackage().getImplementationVersion();
            if (v != null && !v.isBlank()) {
                return v;
            }
        } catch (Throwable ignored) {
            // usa fallback
        }
        return FALLBACK_VERSION;
    }
}

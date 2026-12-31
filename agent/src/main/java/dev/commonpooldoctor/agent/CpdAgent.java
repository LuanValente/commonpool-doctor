package dev.commonpooldoctor.agent;

import java.io.File;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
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
import java.util.concurrent.ForkJoinPool;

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
    private static volatile JfrRecorder recorder;
    private static volatile StarvationSampler sampler;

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
        //    Com outro javaagent no comando, o modo auto usa MAP: FIELD adiciona um
        //    campo a ForkJoinTask (schema), o que impede o OTel e outros agentes de
        //    adicionarem seus virtual fields via retransformacao.
        boolean foreignAgent = "auto".equals(cfg.mode()) && hasForeignAgent();
        if (foreignAgent) {
            System.err.println("[commonpool-doctor] outro javaagent detectado: modo automatico usando MAP "
                    + "(sem campo em ForkJoinTask)");
            System.err.flush();
        }
        Config transformCfg = foreignAgent ? cfg.withMode("map") : cfg;
        CpdTransformer transformer = new CpdTransformer(transformCfg);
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
        Function<Object, AutoCloseable> attacher = null;
        if (!"off".equals(cfg.propagate())) {
            try {
                attacher = new AppContextAttacher(cfg);
            } catch (Throwable ignored) {
                attacher = null;
            }
        }
        initBridge(capture, attacher);
        initTaskMap(cfg);

        // 8. Gravação JFR + listener de tarefas + CpDAgentInfo (antes do banner).
        JfrRecorder rec = JfrRecorder.start(cfg);
        recorder = rec;
        installShutdownInfo(rec, cfg, mode);
        TaskListenerImpl listener = new TaskListenerImpl(cfg);
        initTaskListener(listener);
        StarvationSampler s = null;
        boolean starvationOn = false;
        if (cfg.starvationEnabled()) {
            try {
                if (ForkJoinPool.commonPool().getParallelism() > 1) {
                    s = new StarvationSampler(cfg);
                    s.start();
                    starvationOn = s.isRunning();
                }
            } catch (Throwable ignored) {
                starvationOn = false;
            }
        }
        sampler = s;
        installSamplerShutdown(s);
        emitAgentInfo(rec, cfg, mode, version());

        // 9. Banner: uma linha com modo, versão e JDK.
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

    /** True se ha outro -javaagent no comando alem deste. Nunca lanca. */
    private static boolean hasForeignAgent() {
        try {
            String own = null;
            try {
                java.security.CodeSource cs = CpdAgent.class.getProtectionDomain().getCodeSource();
                if (cs != null && cs.getLocation() != null) {
                    own = new File(cs.getLocation().toURI()).getCanonicalPath();
                }
            } catch (Throwable ignored) {
                // sem caminho proprio: trata qualquer -javaagent extra como estrangeiro
            }
            for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (arg == null || !arg.startsWith("-javaagent:")) {
                    continue;
                }
                String spec = arg.substring("-javaagent:".length());
                int eq = spec.indexOf('=');
                String jar = (eq >= 0) ? spec.substring(0, eq) : spec;
                jar = jar.trim();
                if (jar.length() >= 2 && jar.startsWith("\"") && jar.endsWith("\"")) {
                    jar = jar.substring(1, jar.length() - 1);
                }
                String canon;
                try {
                    canon = new File(jar).getCanonicalPath();
                } catch (Throwable t) {
                    canon = jar;
                }
                if (own == null || !own.equalsIgnoreCase(canon)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // incerto: mantem auto
        }
        return false;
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

    /** Registra o listener no Bridge (bootstrap) via MethodHandles. */
    private static void initTaskListener(Object listener) {
        try {
            Class<?> bridge = Class.forName(BRIDGE, false, null);
            Class<?> listenerClass = Class.forName(
                    "dev.commonpooldoctor.bootstrap.TaskListener", false, null);
            MethodHandles.publicLookup()
                    .findStatic(bridge, "initTaskTracking",
                            MethodType.methodType(void.class, listenerClass,
                                    Class.forName("dev.commonpooldoctor.bootstrap.TaskContextMap", false, null)))
                    .invoke(listener, existingMapViaBridge(bridge));
        } catch (Throwable t) {
            try {
                System.err.println("[commonpool-doctor] task listener unavailable: " + t);
                System.err.flush();
            } catch (Throwable ignored) {
                // nada a fazer
            }
        }
    }

    private static Object existingMapViaBridge(Class<?> bridge) throws Throwable {
        return MethodHandles.publicLookup()
                .findStatic(bridge, "contextMap",
                        MethodType.methodType(
                                Class.forName("dev.commonpooldoctor.bootstrap.TaskContextMap", false, null)))
                .invoke();
    }

    /** Emite 1 CpDAgentInfo (start); o shutdown hook emite o segundo antes de stop(). */
    private static void emitAgentInfo(Object recObj, Config cfg, String mode, String agentVersion) {
        JfrRecorder rec = (JfrRecorder) recObj;
        try {
            if (rec == null || !rec.isStarted()) {
                return;
            }
            CpDAgentInfo info = new CpDAgentInfo();
            if (!info.isEnabled()) {
                return;
            }
            info.version = agentVersion;
            info.mode = mode;
            try {
                Object map = existingMapViaBridge(Class.forName(BRIDGE, false, null));
                if (map != null && "MAP".equals(mode)) {
                    Object degraded = map.getClass().getMethod("isDegraded").invoke(map);
                    if (Boolean.TRUE.equals(degraded)) {
                        info.mode = "MAP-DEGRADED";
                    }
                }
            } catch (Throwable ignored) {
                // mantém o modo base
            }
            info.jdk = System.getProperty("java.version", "unknown")
                    + " " + System.getProperty("java.vm.version", "");
            info.propagate = cfg.propagate();
            info.blockThresholdMs = cfg.blockThresholdMs();
            info.taskMinDurationMs = cfg.taskMinDurationMs();
            info.taskEventMode = cfg.taskEventMode();
            info.poolScope = cfg.poolScope();
            try {
                ForkJoinPool common = ForkJoinPool.commonPool();
                info.parallelism = common.getParallelism();
                info.poolSize = common.getPoolSize();
            } catch (Throwable ignored) {
                info.parallelism = 0;
                info.poolSize = 0;
            }
            info.starvation = (sampler != null && sampler.isRunning());
            info.jfrFile = cfg.jfrFile();
            info.jfrMaxSize = cfg.jfrMaxSizeRaw();
            info.jfrMaxAge = cfg.jfrMaxAgeRaw();
            info.detectMode = "jfr";
            info.commit();
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    /**
     * Hook de shutdown: emite o segundo CpDAgentInfo e para a gravação.
     * O hook do JfrRecorder é idempotente e pode rodar antes ou depois deste.
     */
    private static void installShutdownInfo(Object recObj, Config cfg, String mode) {
        JfrRecorder rec = (JfrRecorder) recObj;
        try {
            if (rec == null) {
                return;
            }
            Thread hook = new Thread(() -> {
                try {
                    emitAgentInfo(rec, cfg, mode, version());
                } catch (Throwable ignored) {
                    // nunca propaga
                }
                try {
                    rec.stop();
                } catch (Throwable ignored) {
                    // nunca propaga
                }
            }, "commonpool-doctor-info-shutdown");
            hook.setDaemon(true);
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (Throwable ignored) {
            // JVM encerrando: sem segundo info
        }
    }

    /** Shutdown: para o sampler (emite episódio aberto, se houver) antes do stop da gravação. */
    private static void installSamplerShutdown(Object samplerObj) {
        try {
            StarvationSampler s = (StarvationSampler) samplerObj;
            if (s == null) return;
            Thread hook = new Thread(() -> {
                try { s.stop(); } catch (Throwable ignored) {}
                // dá tempo de o sampler emitir o episódio final antes de a gravação fechar
                try { Thread.sleep(50L); } catch (Throwable ignored) {}
            }, "commonpool-doctor-sampler-stop");
            hook.setDaemon(true);
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (Throwable ignored) {
            // nunca propaga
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

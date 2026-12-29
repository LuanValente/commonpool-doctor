package dev.commonpooldoctor.agent;

import jdk.jfr.Recording;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Gravação JFR própria do agente (doc 07 §1.5/§1.6): nome
 * {@code commonpool-doctor}, destino {@code jfr.file}, {@code toDisk},
 * {@code maxSize}/{@code maxAge}, os 8 eventos JDK de bloqueio com
 * {@code threshold = block.threshold}. Shutdown hook {@code stop()}+{@code close()}
 * idempotente. Falha -> 1 aviso e o app segue sem gravação.
 */
final class JfrRecorder {
    private static final String[] BLOCK_EVENTS = {
            "jdk.ThreadPark",
            "jdk.JavaMonitorEnter",
            "jdk.JavaMonitorWait",
            "jdk.ThreadSleep",
            "jdk.SocketRead",
            "jdk.SocketWrite",
            "jdk.FileRead",
            "jdk.FileWrite",
    };

    private final Config cfg;
    private final Recording recording;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private volatile boolean started;

    private JfrRecorder(Config cfg, Recording recording) {
        this.cfg = cfg;
        this.recording = recording;
    }

    boolean isStarted() {
        return started;
    }

    static JfrRecorder start(Config cfg) {
        Recording recording = null;
        try {
            recording = new Recording();
            recording.setName("commonpool-doctor");
            Path dest = Paths.get(cfg.jfrFile());
            recording.setDestination(dest);
            recording.setToDisk(true);
            long maxSize = cfg.jfrMaxSizeBytes();
            long maxAgeMs = cfg.jfrMaxAgeMillis();
            recording.setMaxSize(maxSize > 0 ? maxSize : 256L * 1024 * 1024);
            recording.setMaxAge(Duration.ofMillis(maxAgeMs > 0 ? maxAgeMs : 30L * 60 * 1000));
            String thresholdMs = String.valueOf(cfg.blockThresholdMs());
            for (String eventName : BLOCK_EVENTS) {
                try {
                    recording.enable(eventName).withThreshold(Duration.ofMillis(cfg.blockThresholdMs())).withStackTrace();
                } catch (Throwable ignored) {
                    // evento ausente nesta JDK: o CLI reaplica o threshold no join
                }
            }
            recording.enable(CpDTaskExec.class);
            recording.enable(CpDStarvation.class);
            recording.enable(CpDAgentInfo.class);
            recording.start();
            JfrRecorder recorder = new JfrRecorder(cfg, recording);
            recorder.started = true;
            Thread hook = new Thread(recorder::stop, "commonpool-doctor-jfr-shutdown");
            hook.setDaemon(true);
            try {
                Runtime.getRuntime().addShutdownHook(hook);
            } catch (Throwable ignored) {
                // JVM já encerrando: sem hook, o arquivo fica como o JFR deixar
            }
            return recorder;
        } catch (Throwable t) {
            try {
                if (recording != null) {
                    recording.close();
                }
            } catch (Throwable ignored) {
                // nada a fazer
            }
            System.err.println("[commonpool-doctor] JFR unavailable; app continues without recording: " + t);
            System.err.flush();
            return null;
        }
    }

    /** Idempotente e thread-safe: stop + close uma única vez. */
    void stop() {
        try {
            if (!stopped.compareAndSet(false, true)) {
                return;
            }
            try {
                recording.stop();
            } catch (Throwable ignored) {
                // já parado
            }
            try {
                recording.close();
            } catch (Throwable ignored) {
                // já fechado
            }
        } catch (Throwable ignored) {
            // nunca propaga
        }
    }

    Config config() {
        return cfg;
    }
}
